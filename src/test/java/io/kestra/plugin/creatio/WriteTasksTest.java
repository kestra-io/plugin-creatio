package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.flows.State;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class WriteTasksTest {
    private static final String BATCH = "/0/odata/$batch";

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeEach
    void setUp() {
        TestSupport.stubToken();
    }

    private Create.CreateBuilder<?, ?> create(WireMockRuntimeInfo info) {
        return Create.builder().id(IdUtils.create()).type(Create.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value")).entity(Property.ofValue("Contact"));
    }

    private List<Map<String, Object>> rows(int count) {
        var rows = new ArrayList<Map<String, Object>>();
        for (var i = 0; i < count; i++) {
            rows.add(Map.of("Name", "row-" + i));
        }
        return rows;
    }

    private void stubBatch(String firstRowName, String response) {
        stubFor(post(urlPathEqualTo(BATCH)).withRequestBody(matchingJsonPath("$.requests[0].body.Name", equalTo(firstRowName))).willReturn(okJson(response)));
    }

    @Test
    void createShouldSplit250RowsIntoThreeBatches(WireMockRuntimeInfo info) throws Exception {
        stubBatch("row-0", TestSupport.batchResponse(allStatus(100, 201)));
        stubBatch("row-100", TestSupport.batchResponse(allStatus(100, 201)));
        stubBatch("row-200", TestSupport.batchResponse(allStatus(50, 201)));

        var output = create(info).from(rows(250)).build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(250));
        assertThat(output.getFailed(), is(0));
        assertThat(output.getFailedRows(), nullValue());
        assertThat(output.getIds(), hasSize(250));
        assertThat(output.finalState(), is(Optional.empty()));
        verify(3, postRequestedFor(urlPathEqualTo(BATCH))
            .withHeader("Authorization", equalTo("Bearer test-token"))
            .withHeader("Content-Type", containing("IEEE754Compatible=true"))
            .withRequestBody(matchingJsonPath("$.requests[0].method", equalTo("POST")))
            .withRequestBody(matchingJsonPath("$.requests[0].url", equalTo("Contact"))));
    }

    @Test
    void createShouldReportPartialFailureWithContinue(WireMockRuntimeInfo info) throws Exception {
        stubBatch("row-0", TestSupport.batchResponse(201, 400, 201));
        var runContext = runContextFactory.of();

        var output = create(info).from(rows(3)).errorMode(Property.ofValue(ErrorMode.CONTINUE)).build().run(runContext);

        assertThat(output.getCreated(), is(2));
        assertThat(output.getFailed(), is(1));
        var failed = TestSupport.readIon(runContext, output.getFailedRows());
        assertThat(failed, hasSize(1));
        assertThat(failed.getFirst().get("status"), is(400));
        assertThat(String.valueOf(failed.getFirst().get("error")), containsString("Field is invalid"));
        assertThat(output.finalState(), is(Optional.of(State.Type.WARNING)));
        verify(postRequestedFor(urlPathEqualTo(BATCH)).withHeader("Prefer", equalTo("continue-on-error"))
            .withRequestBody(matchingJsonPath("$.requests[1].headers.Prefer", equalTo("continue-on-error"))));
    }

    @Test
    void createShouldFailAndCountUnprocessedRowsWithFail(WireMockRuntimeInfo info) {
        stubBatch("row-0", "{\"responses\":[{\"id\":\"0\",\"status\":201,\"body\":{\"Id\":\"x\"}},{\"id\":\"1\",\"status\":400,\"body\":{\"error\":{\"message\":\"Bad\"}}}]}");

        var error = assertThrows(CreatioException.class, () -> create(info).from(rows(3)).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("Failed on 2 row(s)"));
        assertThat(error.getMessage(), containsString("Bad"));
    }

    @Test
    void createShouldKeepGoingAfterAWholeBatchFailsWithContinue(WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo(BATCH)).withRequestBody(matchingJsonPath("$.requests[0].body.Name", equalTo("row-0")))
            .willReturn(aResponse().withStatus(500).withBody("{\"error\":{\"message\":\"Server error\"}}")));
        stubBatch("row-2", TestSupport.batchResponse(201, 201));
        var runContext = runContextFactory.of();

        var output = create(info).from(rows(4)).chunkSize(Property.ofValue(2)).errorMode(Property.ofValue(ErrorMode.CONTINUE)).build().run(runContext);

        assertThat(output.getCreated(), is(2));
        assertThat(output.getFailed(), is(2));
        var failed = TestSupport.readIon(runContext, output.getFailedRows());
        assertThat(failed, hasSize(2));
        assertThat(failed.getFirst().get("status"), is(500));
        assertThat(String.valueOf(failed.getFirst().get("error")), containsString("Server error"));
    }

    @Test
    void createShouldThrowWhenAWholeBatchFailsWithFail(WireMockRuntimeInfo info) {
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(aResponse().withStatus(500)));

        assertThrows(CreatioException.class, () -> create(info).from(rows(2)).build().run(runContextFactory.of()));
    }

    @Test
    void createShouldDoNothingForEmptyInput(WireMockRuntimeInfo info) throws Exception {
        var output = create(info).from(List.of()).build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(0));
        verify(0, postRequestedFor(urlPathEqualTo(BATCH)));
    }

    @Test
    void updateShouldPatchByIdAndRejectRowsWithoutId(WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(204))));
        var task = Update.builder().id(IdUtils.create()).type(Update.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value")).entity(Property.ofValue("Contact"))
            .errorMode(Property.ofValue(ErrorMode.CONTINUE))
            .from(List.of(Map.of("Id", TestSupport.GUID_1, "MobilePhone", "123"), Map.of("MobilePhone", "456")))
            .build();

        var output = task.run(runContextFactory.of());

        assertThat(output.getUpdated(), is(1));
        assertThat(output.getFailed(), is(1));
        assertThat(output.finalState(), is(Optional.of(State.Type.WARNING)));
        assertThat(output.getFailedRows(), is(notNullValue()));
        verify(postRequestedFor(urlPathEqualTo(BATCH))
            .withRequestBody(matchingJsonPath("$.requests[0].method", equalTo("PATCH")))
            .withRequestBody(matchingJsonPath("$.requests[0].url", equalTo("Contact(" + TestSupport.GUID_1 + ")")))
            .withRequestBody(matchingJsonPath("$.requests[0].body.MobilePhone", equalTo("123"))));
    }

    @Test
    void deleteShouldRemoveRecordsById(WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(204, 404))));
        var task = Delete.builder().id(IdUtils.create()).type(Delete.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value")).entity(Property.ofValue("Contact"))
            .errorMode(Property.ofValue(ErrorMode.CONTINUE))
            .ids(Property.ofValue(List.of(TestSupport.GUID_1, TestSupport.GUID_2)))
            .build();

        var output = task.run(runContextFactory.of());

        assertThat(output.getDeleted(), is(1));
        assertThat(output.getFailed(), is(1));
        assertThat(output.finalState(), is(Optional.of(State.Type.WARNING)));
        verify(postRequestedFor(urlPathEqualTo(BATCH))
            .withRequestBody(matchingJsonPath("$.requests[0].method", equalTo("DELETE")))
            .withRequestBody(matchingJsonPath("$.requests[1].url", equalTo("Contact(" + TestSupport.GUID_2 + ")"))));
    }

    @Test
    void shouldRejectChunkSizeAbove100(WireMockRuntimeInfo info) {
        assertThrows(IllegalArgumentException.class, () -> create(info).from(rows(1)).chunkSize(Property.ofValue(101)).build().run(runContextFactory.of()));
    }

    private static int[] allStatus(int count, int status) {
        var statuses = new int[count];
        Arrays.fill(statuses, status);
        return statuses;
    }
}
