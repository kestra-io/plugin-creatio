package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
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
class QueryTest {
    @Inject
    private RunContextFactory runContextFactory;

    @BeforeEach
    void setUp() {
        TestSupport.stubToken();
    }

    private Query.QueryBuilder<?, ?> query(WireMockRuntimeInfo info) {
        return Query.builder()
            .id(IdUtils.create())
            .type(Query.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info)))
            .identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("client-id"))
            .clientSecret(Property.ofValue("client-secret"))
            .entity(Property.ofValue("Contact"));
    }

    @Test
    void shouldPageWithTopAndSkipAndSendBearerToken(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$top", equalTo("2")).withQueryParam("$skip", absent())
            .willReturn(okJson("{\"value\":[{\"Id\":\"1\",\"Name\":\"A\"},{\"Id\":\"2\",\"Name\":\"B\"}]}")));
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$top", equalTo("2")).withQueryParam("$skip", equalTo("2"))
            .willReturn(okJson("{\"value\":[{\"Id\":\"3\",\"Name\":\"C\"}]}")));

        var output = query(info).pageSize(Property.ofValue(2)).filter(Property.ofValue("contains(Name, 'o''x')"))
            .orderBy(Property.ofValue("Name asc")).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(3L));
        assertThat(output.getRows(), hasSize(3));
        verify(getRequestedFor(urlPathEqualTo("/0/odata/Contact"))
            .withQueryParam("$orderby", equalTo("Name asc,Id"))
            .withQueryParam("$filter", equalTo("contains(Name, 'o''x')"))
            .withHeader("Authorization", equalTo("Bearer test-token"))
            .withHeader("Accept", equalTo("application/json")));
    }

    @Test
    void shouldFollowNextLinkWhenPresent(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$skiptoken", absent())
            .willReturn(okJson("{\"value\":[{\"Id\":\"1\"}],\"@odata.nextLink\":\"%s/0/odata/Contact?$skiptoken=abc\"}".formatted(TestSupport.url(info)))));
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$skiptoken", equalTo("abc"))
            .willReturn(okJson("{\"value\":[{\"Id\":\"2\"}]}")));

        var output = query(info).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(2L));
    }

    @Test
    void shouldRefuseNextLinkToAnotherHost(WireMockRuntimeInfo info) {
        stubFor(get(urlPathEqualTo("/0/odata/Contact"))
            .willReturn(okJson("{\"value\":[{\"Id\":\"1\"}],\"@odata.nextLink\":\"http://evil.example.com/0/odata/Contact?$skiptoken=abc\"}")));

        var error = assertThrows(CreatioException.class, () -> query(info).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("another scheme, host or port"));
    }

    @Test
    void shouldRefuseNextLinkThatDowngradesToHttp() {
        var base = URI.create("https://creatio.example.com");

        assertThrows(CreatioException.class, () -> CreatioConnection.sameOrigin(base, "http://creatio.example.com/0/odata/Contact?$skiptoken=a"));
        assertThrows(CreatioException.class, () -> CreatioConnection.sameOrigin(base, "https://creatio.example.com:8443/0/odata/Contact"));
    }

    @Test
    void shouldTreatDefaultPortsAsEqualForNextLink() {
        assertThat(CreatioConnection.sameOrigin(URI.create("https://creatio.example.com"), "https://creatio.example.com:443/0/odata/Contact").getPort(), is(443));
        assertThat(CreatioConnection.sameOrigin(URI.create("http://creatio.example.com"), "http://creatio.example.com:80/x").getPort(), is(80));
        assertThat(CreatioConnection.sameOrigin(URI.create("https://creatio.example.com"), "/0/odata/Contact?$skiptoken=a").getHost(), is("creatio.example.com"));
    }

    @Test
    void shouldTruncateToTop(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$skip", absent())
            .willReturn(okJson("{\"value\":[{\"Id\":\"1\"},{\"Id\":\"2\"}]}")));
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$skip", equalTo("2")).withQueryParam("$top", equalTo("1"))
            .willReturn(okJson("{\"value\":[{\"Id\":\"3\"},{\"Id\":\"4\"}]}")));

        var output = query(info).pageSize(Property.ofValue(2)).top(Property.ofValue(3)).build().run(runContextFactory.of());

        assertThat(output.getRows(), hasSize(3));
    }

    @Test
    void shouldFetchOne(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$top", equalTo("1"))
            .willReturn(okJson("{\"value\":[{\"Id\":\"1\",\"Name\":\"A\"}]}")));

        var output = query(info).fetchType(Property.ofValue(FetchType.FETCH_ONE)).build().run(runContextFactory.of());

        assertThat(output.getRow().get("Name"), is("A"));
        assertThat(output.getRows(), nullValue());
    }

    @Test
    void shouldReturnNoRowWhenNothingMatches(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[]}")));

        var output = query(info).fetchType(Property.ofValue(FetchType.FETCH_ONE)).build().run(runContextFactory.of());

        assertThat(output.getRow(), nullValue());
        assertThat(output.getSize(), is(0L));
    }

    @Test
    void shouldStoreRowsInInternalStorage(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[{\"Id\":\"1\"},{\"Id\":\"2\"}]}")));
        var runContext = runContextFactory.of();

        var output = query(info).fetchType(Property.ofValue(FetchType.STORE)).build().run(runContext);

        assertThat(output.getUri(), is(notNullValue()));
        assertThat(TestSupport.readIon(runContext, output.getUri()), hasSize(2));
        assertThat(output.getRows(), nullValue());
    }

    @Test
    void shouldCountWithFetchTypeNone(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[{\"Id\":\"1\"}]}")));

        var output = query(info).fetchType(Property.ofValue(FetchType.NONE)).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
        assertThat(output.getRows(), nullValue());
        assertThat(output.getUri(), nullValue());
    }

    @Test
    void shouldAuthenticateAgainOnceAfter401(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).inScenario("expiry").whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(401)).willSetStateTo("renewed"));
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).inScenario("expiry").whenScenarioStateIs("renewed")
            .willReturn(okJson("{\"value\":[{\"Id\":\"1\"}]}")));

        var output = query(info).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
        verify(2, postRequestedFor(urlPathEqualTo("/connect/token")));
    }

    @Test
    void shouldRetryOnTooManyRequests(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).inScenario("throttle").whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(429)).willSetStateTo("ok"));
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).inScenario("throttle").whenScenarioStateIs("ok")
            .willReturn(okJson("{\"value\":[{\"Id\":\"1\"}]}")));

        var output = query(info).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
    }

    @Test
    void shouldExplainUnknownEntity(WireMockRuntimeInfo info) {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(aResponse().withStatus(404).withBody("{\"error\":{\"message\":\"Resource not found\"}}")));

        var error = assertThrows(CreatioException.class, () -> query(info).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("odataPath"));
    }

    @Test
    void shouldHonorCustomOdataPath(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/odata/Contact")).willReturn(okJson("{\"value\":[{\"Id\":\"1\"}]}")));

        var output = query(info).odataPath(Property.ofValue("odata/")).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
    }

    @Test
    void shouldRejectInvalidEntityName(WireMockRuntimeInfo info) {
        assertThrows(IllegalArgumentException.class, () -> query(info).entity(Property.ofValue("Contact/../x")).build().run(runContextFactory.of()));
    }

    @Test
    void shouldSendExpandAndSelect(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[]}")));

        query(info).select(Property.ofValue(List.of("Id", "Name"))).expand(Property.ofValue(List.of("Account"))).build().run(runContextFactory.of());

        verify(getRequestedFor(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$select", equalTo("Id,Name")).withQueryParam("$expand", containing("Account")));
    }
}
