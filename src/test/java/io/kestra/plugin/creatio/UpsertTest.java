package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.flows.State;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.moreThan;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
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
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class UpsertTest {
    private static final String BATCH = "/0/odata/$batch";
    private static final String CONTACT = "/0/odata/Contact";

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeEach
    void setUp() {
        TestSupport.stubToken();
    }

    private Upsert.UpsertBuilder<?, ?> upsert(WireMockRuntimeInfo info, Object from, String... keys) {
        return upsertWithDefaultErrorMode(info, from, keys).errorMode(Property.ofValue(ErrorMode.CONTINUE));
    }

    private Upsert.UpsertBuilder<?, ?> upsertWithDefaultErrorMode(WireMockRuntimeInfo info, Object from, String... keys) {
        return Upsert.builder().id(IdUtils.create()).type(Upsert.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value")).entity(Property.ofValue("Contact"))
            .from(from).keyFields(Property.ofValue(List.of(keys)));
    }

    private void stubLookup(String filter, String valueJson) {
        stubFor(get(urlPathEqualTo(CONTACT)).withQueryParam("$filter", equalTo(filter)).willReturn(okJson("{\"value\":" + valueJson + "}")));
    }

    @Test
    void shouldPatchExistingAndPostMissingRowsWithMapping(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(Email eq 'a@x.com') or (Email eq 'b@x.com')", "[{\"Id\":\"%s\",\"Email\":\"A@X.com\"}]".formatted(TestSupport.GUID_1));
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(204, 201))));
        var rows = List.<Map<String, Object>>of(Map.of("EMAIL", "a@x.com", "FIRST_NAME", "Ann"), Map.of("EMAIL", "b@x.com", "FIRST_NAME", "Bob"));

        var output = upsert(info, rows, "Email")
            .mapping(Property.ofValue(Map.of("EMAIL", "Email", "FIRST_NAME", "GivenName"))).build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
        assertThat(output.getUpdated(), is(1));
        assertThat(output.getFailed(), is(0));
        verify(postRequestedFor(urlPathEqualTo(BATCH))
            .withRequestBody(matchingJsonPath("$.requests[0].method", equalTo("PATCH")))
            .withRequestBody(matchingJsonPath("$.requests[0].url", equalTo("Contact(" + TestSupport.GUID_1 + ")")))
            .withRequestBody(matchingJsonPath("$.requests[0].body.GivenName", equalTo("Ann")))
            .withRequestBody(matchingJsonPath("$.requests[1].method", equalTo("POST")))
            .withRequestBody(matchingJsonPath("$.requests[1].body.Email", equalTo("b@x.com"))));
    }

    @Test
    void shouldLookUpCompositeKeys(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(Email eq 'a@x.com' and Code eq 5)", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        var output = upsert(info, List.of(Map.of("Email", "a@x.com", "Code", 5)), "Email", "Code").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
    }

    @Test
    void shouldEscapeQuotesInKeyValues(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(Name eq 'O''Brien & Co #1')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        var output = upsert(info, List.of(Map.of("Name", "O'Brien & Co #1")), "Name").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
    }

    @Test
    void shouldReportAmbiguousKeyWithoutWriting(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(Email eq 'a@x.com')", "[{\"Id\":\"%s\",\"Email\":\"a@x.com\"},{\"Id\":\"%s\",\"Email\":\"a@x.com\"}]".formatted(TestSupport.GUID_1, TestSupport.GUID_2));
        var runContext = runContextFactory.of();

        var output = upsert(info, List.of(Map.of("Email", "a@x.com")), "Email").build().run(runContext);

        assertThat(output.getFailed(), is(1));
        assertThat(String.valueOf(TestSupport.readIon(runContext, output.getFailedRows()).getFirst().get("error")), containsString("make the key unique"));
        verify(0, postRequestedFor(urlPathEqualTo(BATCH)));
    }

    @Test
    void shouldRejectRowsWithMissingKeyOrDuplicateKey(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(Email eq 'a@x.com')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));
        var rows = List.<Map<String, Object>>of(Map.of("Email", "a@x.com"), Map.of("Email", "A@x.com"), Map.of("Name", "no key"));

        var output = upsert(info, rows, "Email").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
        assertThat(output.getFailed(), is(2));
        assertThat(output.finalState(), is(Optional.of(State.Type.WARNING)));
    }

    @Test
    void shouldReadRowsFromInternalStorage(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(Email eq 'a@x.com')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));
        var runContext = runContextFactory.of();
        var uri = TestSupport.storeIon(runContext, List.of(Map.of("Email", "a@x.com")));

        var output = upsert(info, uri.toString(), "Email").build().run(runContext);

        assertThat(output.getCreated(), is(1));
    }

    // unverified against Creatio docs: GUID literal syntax in $filter
    @Test
    void shouldSendGuidKeysUnquoted(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(UsrExternalId eq " + TestSupport.GUID_1 + ")", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        var output = upsert(info, List.of(Map.of("UsrExternalId", TestSupport.GUID_1)), "UsrExternalId").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
    }

    // unverified against Creatio docs: shape of a failed sub-response in $batch
    @Test
    void shouldReportFailedSubRequest(WireMockRuntimeInfo info) throws Exception {
        stubLookup("(Email eq 'a@x.com')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(400))));
        var runContext = runContextFactory.of();

        var output = upsert(info, List.of(Map.of("Email", "a@x.com")), "Email").build().run(runContext);

        assertThat(output.getFailed(), is(1));
        assertThat(TestSupport.readIon(runContext, output.getFailedRows()), hasSize(1));
    }

    // unverified against Creatio docs: the docs only say that $metadata returns XML, the CSDL shape below is the OData 4 standard one
    private static final String METADATA = """
            <?xml version="1.0" encoding="utf-8"?>
            <edmx:Edmx Version="4.0" xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx">
              <edmx:DataServices>
                <Schema Namespace="Terrasoft.Configuration" xmlns="http://docs.oasis-open.org/odata/ns/edm">
                  <EntityType Name="BaseEntity"><Key><PropertyRef Name="Id"/></Key><Property Name="Id" Type="Edm.Guid" Nullable="false"/></EntityType>
                  <EntityType Name="Contact" BaseType="Terrasoft.Configuration.BaseEntity">%s</EntityType>
                  <EntityContainer Name="Container"><EntitySet Name="Contact" EntityType="Terrasoft.Configuration.Contact"/></EntityContainer>
                </Schema>
              </edmx:DataServices>
            </edmx:Edmx>""";

    private void stubMetadata(String properties) {
        stubFor(get(urlPathEqualTo("/0/odata/$metadata")).willReturn(okXml(METADATA.formatted(properties))));
    }

    private static ResponseDefinitionBuilder okXml(String body) {
        return ok(body).withHeader("Content-Type", "application/xml");
    }

    @Test
    void shouldQuoteGuidShapedValueInTextColumn(WireMockRuntimeInfo info) throws Exception {
        stubMetadata("<Property Name=\"UsrExternalId\" Type=\"Edm.String\"/>");
        stubLookup("(UsrExternalId eq '" + TestSupport.GUID_1 + "')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        var output = upsert(info, List.of(Map.of("UsrExternalId", TestSupport.GUID_1)), "UsrExternalId").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
    }

    @Test
    void shouldLeaveGuidColumnUnquotedAndQuoteNumbersInTextColumn(WireMockRuntimeInfo info) throws Exception {
        stubMetadata("<Property Name=\"AccountId\" Type=\"Edm.Guid\"/><Property Name=\"UsrCode\" Type=\"Edm.String\"/>");
        stubLookup("(AccountId eq " + TestSupport.GUID_1 + " and UsrCode eq '5')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        var output = upsert(info, List.of(Map.of("AccountId", TestSupport.GUID_1, "UsrCode", 5)), "AccountId", "UsrCode").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
    }

    @Test
    void shouldRejectValueThatDoesNotMatchTheColumnType(WireMockRuntimeInfo info) throws Exception {
        stubMetadata("<Property Name=\"UsrNumber\" Type=\"Edm.Int32\"/>");
        var runContext = runContextFactory.of();

        var output = upsert(info, List.of(Map.of("UsrNumber", "1 or true")), "UsrNumber").build().run(runContext);

        assertThat(output.getFailed(), is(1));
        assertThat(String.valueOf(TestSupport.readIon(runContext, output.getFailedRows()).getFirst().get("error")), containsString("not a valid Edm.Int32"));
        verify(0, getRequestedFor(urlPathEqualTo(CONTACT)));
    }

    @Test
    void shouldReadMetadataOncePerRun(WireMockRuntimeInfo info) throws Exception {
        stubMetadata("<Property Name=\"Email\" Type=\"Edm.String\"/>");
        stubFor(get(urlPathEqualTo(CONTACT)).willReturn(okJson("{\"value\":[]}")));
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        upsert(info, List.of(Map.of("Email", "a@x.com"), Map.of("Email", "b@x.com")), "Email").chunkSize(Property.ofValue(1)).build().run(runContextFactory.of());

        verify(1, getRequestedFor(urlPathEqualTo("/0/odata/$metadata")));
        verify(2, getRequestedFor(urlPathEqualTo(CONTACT)));
    }

    @Test
    void shouldRetryMetadataWhenThrottled(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/$metadata")).inScenario("throttle").whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(429)).willSetStateTo("ok"));
        stubFor(get(urlPathEqualTo("/0/odata/$metadata")).inScenario("throttle").whenScenarioStateIs("ok")
            .willReturn(okXml(METADATA.formatted("<Property Name=\"UsrExternalId\" Type=\"Edm.String\"/>"))));
        stubLookup("(UsrExternalId eq '" + TestSupport.GUID_1 + "')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        var output = upsert(info, List.of(Map.of("UsrExternalId", TestSupport.GUID_1)), "UsrExternalId").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
        verify(2, getRequestedFor(urlPathEqualTo("/0/odata/$metadata")));
    }

    @Test
    void shouldFallBackToGuessingWhenMetadataIsUnreadable(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/$metadata")).willReturn(okXml("<not-metadata/>")));
        stubLookup("(UsrExternalId eq " + TestSupport.GUID_1 + ")", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));

        var output = upsert(info, List.of(Map.of("UsrExternalId", TestSupport.GUID_1)), "UsrExternalId").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
    }

    @Test
    void shouldSplitLookupWhenEncodedFilterIsTooLong(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACT)).willReturn(okJson("{\"value\":[]}")));
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(IntStream.generate(() -> 201).limit(60).toArray()))));
        var rows = IntStream.range(0, 60).<Map<String, Object>>mapToObj(i -> Map.of("Email", "user-%d@example.com".formatted(i))).toList();

        var output = upsert(info, rows, "Email").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(60));
        verify(moreThan(1), getRequestedFor(urlPathEqualTo(CONTACT)));
    }

    @Test
    void shouldFailRowsOfAChunkWhoseLookupFailsWithContinue(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACT)).withQueryParam("$filter", equalTo("(Email eq 'a@x.com')")).willReturn(aResponse().withStatus(500)));
        stubLookup("(Email eq 'b@x.com')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));
        var runContext = runContextFactory.of();

        var output = upsert(info, List.of(Map.of("Email", "a@x.com"), Map.of("Email", "b@x.com")), "Email").chunkSize(Property.ofValue(1)).build().run(runContext);

        assertThat(output.getFailed(), is(1));
        assertThat(output.getCreated(), is(1));
        assertThat(TestSupport.readIon(runContext, output.getFailedRows()).getFirst().get("status"), is(500));
    }

    @Test
    void shouldStopAtFirstChunkWithErrorByDefault(WireMockRuntimeInfo info) {
        stubLookup("(Email eq 'a@x.com')", "[]");
        stubFor(post(urlPathEqualTo(BATCH)).willReturn(okJson(TestSupport.batchResponse(201))));
        var runContext = runContextFactory.of();

        var error = assertThrows(CreatioException.class, () -> upsertWithDefaultErrorMode(info, List.of(Map.of("Email", "a@x.com"), Map.of("Name", "no key")), "Email").build().run(runContext));

        assertThat(error.getMessage(), containsString("Failed on 1 row(s)"));
        assertThat(error.getMessage(), containsString("Missing or null key field(s): Email"));
        assertThat(error.getMessage(), containsString("kestra://"));
        verify(0, postRequestedFor(urlPathEqualTo(BATCH)));
    }

    @Test
    void shouldRequireKeyFields(WireMockRuntimeInfo info) {
        assertThrows(IllegalArgumentException.class, () -> upsert(info, List.of(Map.of("Email", "a")), new String[0]).build().run(runContextFactory.of()));
    }
}
