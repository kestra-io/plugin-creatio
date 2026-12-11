package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

// The OData 3 service is only partly documented by Creatio: tests marked "unverified against Creatio docs" follow the standard WCF Data Services behavior and are covered by CreatioIT.
@KestraTest
@WireMockTest
class ODataV3Test {
    private static final String ROOT = "/0/ServiceModel/EntityDataService.svc";
    private static final String CONTACTS = ROOT + "/ContactCollection";
    private static final String ATOM = "application/atom+xml; type=entry";
    private static final String VERBOSE_JSON = "application/json; odata=verbose";
    private static final String KEY_1 = ROOT + "/ContactCollection(guid'" + TestSupport.GUID_1 + "')";

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeEach
    void setUp() {
        TestSupport.stubToken();
    }

    private static String entry(String... properties) {
        return "<entry><id>x</id><content type=\"application/xml\"><m:properties>" + String.join("", properties) + "</m:properties></content></entry>";
    }

    private static String feed(String... entriesAndLinks) {
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:d="http://schemas.microsoft.com/ado/2007/08/dataservices" xmlns:m="http://schemas.microsoft.com/ado/2007/08/dataservices/metadata">
            <title type="text">ContactCollection</title>%s</feed>""".formatted(String.join("", entriesAndLinks));
    }

    private static String contact(String id, String name) {
        return entry("<d:Id m:type=\"Edm.Guid\">" + id + "</d:Id>", "<d:Name>" + name + "</d:Name>");
    }

    private static ResponseDefinitionBuilder atom(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/atom+xml;type=feed;charset=utf-8").withBody(body);
    }

    private static ResponseDefinitionBuilder xmlError(int status, String message) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/xml")
            .withBody("<error xmlns=\"http://schemas.microsoft.com/ado/2007/08/dataservices/metadata\"><code></code><message xml:lang=\"en-US\">" + message + "</message></error>");
    }

    private Query.QueryBuilder<?, ?> query(WireMockRuntimeInfo info) {
        return Query.builder().id(IdUtils.create()).type(Query.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .odataVersion(Property.ofValue(ODataVersion.V3)).entity(Property.ofValue("Contact"));
    }

    private Create.CreateBuilder<?, ?> create(WireMockRuntimeInfo info) {
        return Create.builder().id(IdUtils.create()).type(Create.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .odataVersion(Property.ofValue(ODataVersion.V3)).entity(Property.ofValue("Contact"));
    }

    private List<Map<String, Object>> rows(int count) {
        var rows = new ArrayList<Map<String, Object>>();
        for (var i = 0; i < count; i++) {
            rows.add(Map.of("Name", "row-" + i));
        }
        return rows;
    }

    @Test
    void queryShouldParseAtomRowsWithTypedAndNullValues(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACTS)).willReturn(atom(feed(
            entry("<d:Id m:type=\"Edm.Guid\">" + TestSupport.GUID_1 + "</d:Id>", "<d:Name>Ada</d:Name>", "<d:Age m:type=\"Edm.Int32\">36</d:Age>",
                "<d:Score m:type=\"Edm.Decimal\">12.50</d:Score>", "<d:Active m:type=\"Edm.Boolean\">true</d:Active>",
                "<d:ModifiedOn m:type=\"Edm.DateTime\">2026-01-01T10:00:00</d:ModifiedOn>", "<d:Phone m:null=\"true\"/>")))));

        var output = query(info).select(Property.ofValue(List.of("Id", "Name"))).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
        var row = output.getRows().getFirst();
        assertThat(row.get("Id"), is(TestSupport.GUID_1));
        assertThat(row.get("Age"), is(36));
        assertThat(row.get("Score"), is(new BigDecimal("12.50")));
        assertThat(row.get("Active"), is(true));
        assertThat(row.get("ModifiedOn"), is("2026-01-01T10:00:00Z"));
        assertThat(row.get("Phone"), nullValue());
        verify(getRequestedFor(urlPathEqualTo(CONTACTS))
            .withHeader("Accept", equalTo(ATOM))
            .withHeader("Authorization", equalTo("Bearer test-token"))
            .withQueryParam("$orderby", equalTo("Id"))
            .withQueryParam("$select", equalTo("Id,Name")));
    }

    @Test
    void queryShouldFollowTheNextLinkOnlyWhenPresent(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACTS)).withQueryParam("$skip", absent())
            .willReturn(atom(feed(contact(TestSupport.GUID_1, "A"), contact(TestSupport.GUID_2, "B"), "<link rel=\"next\" href=\"" + TestSupport.url(info) + CONTACTS + "?$skip=2\"/>"))));
        stubFor(get(urlPathEqualTo(CONTACTS)).withQueryParam("$skip", equalTo("2")).willReturn(atom(feed(contact("00000000-0000-0000-0000-000000000003", "C")))));

        var output = query(info).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(3L));
        verify(2, getRequestedFor(urlPathEqualTo(CONTACTS)));
    }

    @Test
    void queryShouldRefuseANextLinkToAnotherHost(WireMockRuntimeInfo info) {
        stubFor(get(urlPathEqualTo(CONTACTS)).willReturn(atom(feed(contact(TestSupport.GUID_1, "A"), "<link rel=\"next\" href=\"http://evil.example.com/ContactCollection?$skip=1\"/>"))));

        var error = assertThrows(CreatioException.class, () -> query(info).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("another scheme, host or port"));
    }

    @Test
    void queryShouldPageWithSkipWhenThereIsNoNextLink(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACTS)).withQueryParam("$skip", absent()).willReturn(atom(feed(contact(TestSupport.GUID_1, "A"), contact(TestSupport.GUID_2, "B")))));
        stubFor(get(urlPathEqualTo(CONTACTS)).withQueryParam("$skip", equalTo("2")).willReturn(atom(feed())));

        var output = query(info).pageSize(Property.ofValue(2)).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(2L));
        verify(getRequestedFor(urlPathEqualTo(CONTACTS)).withQueryParam("$top", equalTo("2")).withQueryParam("$skip", equalTo("2")));
    }

    @Test
    void shouldNotDoubleTheCollectionSuffixAndHonorACustomPath(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/custom/svc/ContactCollection")).willReturn(atom(feed(contact(TestSupport.GUID_1, "A")))));

        var output = query(info).entity(Property.ofValue("ContactCollection")).odataPath(Property.ofValue("/custom/svc/")).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
    }

    @Test
    void shouldKeepTheV4DefaultPathWhenTheVersionIsNotSet(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJsonRows()));

        var output = query(info).odataVersion(null).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
        verify(getRequestedFor(urlPathEqualTo("/0/odata/Contact")).withHeader("Accept", equalTo("application/json")));
    }

    private static ResponseDefinitionBuilder okJsonRows() {
        return okJson("{\"value\":[{\"Id\":\"1\"}]}");
    }

    @Test
    void shouldPointToTheCollectionNameOnNotFound(WireMockRuntimeInfo info) {
        stubFor(get(urlPathEqualTo(CONTACTS)).willReturn(xmlError(404, "Resource not found for the segment 'ContactCollection'.")));

        var error = assertThrows(CreatioException.class, () -> query(info).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("Collection"));
        assertThat(error.getMessage(), containsString("Resource not found for the segment"));
    }

    @Test
    void shouldAuthenticateWithFormsOnV3(WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo("/ServiceModel/AuthService.svc/Login")).willReturn(okJson("{\"Code\":0,\"Message\":\"\"}")
            .withHeader("Set-Cookie", ".ASPXAUTH=auth-cookie; path=/; HttpOnly", "BPMCSRF=csrf-value; path=/")));
        stubFor(get(urlPathEqualTo(CONTACTS)).willReturn(atom(feed(contact(TestSupport.GUID_1, "A")))));

        var output = query(info).clientId(null).clientSecret(null).identityServiceUrl(null)
            .username(Property.ofValue("Supervisor")).password(Property.ofValue("pwd")).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
        verify(getRequestedFor(urlPathEqualTo(CONTACTS))
            .withHeader("BPMCSRF", equalTo("csrf-value"))
            .withHeader("ForceUseSession", equalTo("true"))
            .withHeader("Cookie", containing(".ASPXAUTH=auth-cookie"))
            .withHeader("Accept", equalTo(ATOM)));
    }

    // unverified against Creatio docs: POST response as an Atom entry, one request per row
    @Test
    void createShouldPostEachRowAndReadTheIdFromTheEntryOrTheLocationHeader(WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo(CONTACTS)).withRequestBody(equalToJson("{\"Name\":\"row-0\"}"))
            .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/atom+xml;type=entry").withBody(
                """
                    <entry xmlns="http://www.w3.org/2005/Atom" xmlns:d="http://schemas.microsoft.com/ado/2007/08/dataservices" xmlns:m="http://schemas.microsoft.com/ado/2007/08/dataservices/metadata">
                      <content type="application/xml"><m:properties><d:Id m:type="Edm.Guid">%s</d:Id><d:Name>row-0</d:Name></m:properties></content>
                    </entry>""".formatted(TestSupport.GUID_1))));
        stubFor(post(urlPathEqualTo(CONTACTS)).withRequestBody(equalToJson("{\"Name\":\"row-1\"}"))
            .willReturn(aResponse().withStatus(201).withHeader("Location", TestSupport.url(info) + CONTACTS + "(guid'" + TestSupport.GUID_2 + "')")));

        var output = create(info).from(rows(2)).build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(2));
        assertThat(output.getFailed(), is(0));
        assertThat(output.getIds(), is(List.of(TestSupport.GUID_1, TestSupport.GUID_2)));
        verify(2, postRequestedFor(urlPathEqualTo(CONTACTS))
            .withHeader("Content-Type", equalTo(VERBOSE_JSON))
            .withHeader("Accept", equalTo(ATOM))
            .withHeader("Authorization", equalTo("Bearer test-token")));
        verify(0, postRequestedFor(urlPathEqualTo(ROOT + "/$batch")));
    }

    // unverified against Creatio docs: PATCH on Collection(guid'...') and its 204 answer
    @Test
    void updateShouldPatchEachRecordByGuidKeyWithoutTheIdInTheBody(WireMockRuntimeInfo info) throws Exception {
        stubFor(patch(urlPathEqualTo(KEY_1)).willReturn(aResponse().withStatus(204)));

        var output = Update.builder().id(IdUtils.create()).type(Update.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .odataVersion(Property.ofValue(ODataVersion.V3)).entity(Property.ofValue("Contact"))
            .from(List.of(Map.of("Id", TestSupport.GUID_1, "MobilePhone", "+33102030405"))).build().run(runContextFactory.of());

        assertThat(output.getUpdated(), is(1));
        assertThat(output.finalState(), is(Optional.empty()));
        verify(patchRequestedFor(urlPathEqualTo(KEY_1))
            .withHeader("Content-Type", equalTo(VERBOSE_JSON))
            .withRequestBody(equalToJson("{\"MobilePhone\":\"+33102030405\"}")));
    }

    // unverified against Creatio docs: DELETE on Collection(guid'...')
    @Test
    void deleteShouldSendOneRequestPerRecord(WireMockRuntimeInfo info) throws Exception {
        stubFor(delete(urlPathEqualTo(KEY_1)).willReturn(aResponse().withStatus(204)));
        stubFor(delete(urlPathEqualTo(ROOT + "/ContactCollection(guid'" + TestSupport.GUID_2 + "')")).willReturn(xmlError(404, "Resource not found")));

        var output = Delete.builder().id(IdUtils.create()).type(Delete.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .odataVersion(Property.ofValue(ODataVersion.V3)).entity(Property.ofValue("Contact"))
            .errorMode(Property.ofValue(ErrorMode.CONTINUE))
            .ids(Property.ofValue(List.of(TestSupport.GUID_1, TestSupport.GUID_2, "not-a-guid"))).build().run(runContextFactory.of());

        assertThat(output.getDeleted(), is(1));
        assertThat(output.getFailed(), is(2));
        assertThat(output.finalState(), is(Optional.of(State.Type.WARNING)));
        verify(deleteRequestedFor(urlPathEqualTo(KEY_1)));
    }

    // unverified against Creatio docs: shape of an error answer to a single write
    @Test
    void createShouldReportTheFailedRowAndContinueWithContinue(WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo(CONTACTS)).willReturn(aResponse().withStatus(201)));
        stubFor(post(urlPathEqualTo(CONTACTS)).withRequestBody(equalToJson("{\"Name\":\"row-1\"}")).willReturn(xmlError(400, "Bad value")));
        var runContext = runContextFactory.of();

        var output = create(info).from(rows(3)).errorMode(Property.ofValue(ErrorMode.CONTINUE)).build().run(runContext);

        assertThat(output.getCreated(), is(2));
        assertThat(output.getFailed(), is(1));
        var failed = TestSupport.readIon(runContext, output.getFailedRows());
        assertThat(failed, hasSize(1));
        assertThat(failed.getFirst().get("status"), is(400));
        assertThat(String.valueOf(failed.getFirst().get("error")), is("Bad value"));
        assertThat(output.finalState(), is(Optional.of(State.Type.WARNING)));
        verify(3, postRequestedFor(urlPathEqualTo(CONTACTS)));
    }

    @Test
    void createShouldStopAtTheFirstFailedRowWithFail(WireMockRuntimeInfo info) {
        stubFor(post(urlPathEqualTo(CONTACTS)).willReturn(aResponse().withStatus(201)));
        stubFor(post(urlPathEqualTo(CONTACTS)).withRequestBody(equalToJson("{\"Name\":\"row-1\"}")).willReturn(xmlError(400, "Bad value")));

        var error = assertThrows(CreatioException.class, () -> create(info).from(rows(3)).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("Failed on 2 row(s)"));
        assertThat(error.getMessage(), containsString("Bad value"));
        verify(2, postRequestedFor(urlPathEqualTo(CONTACTS)));
    }

    @Test
    void createShouldRetryARowOnTooManyRequests(WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo(CONTACTS)).inScenario("throttle").whenScenarioStateIs("Started")
            .willReturn(aResponse().withStatus(429)).willSetStateTo("ok"));
        stubFor(post(urlPathEqualTo(CONTACTS)).inScenario("throttle").whenScenarioStateIs("ok").willReturn(aResponse().withStatus(201)));

        var output = create(info).from(rows(1)).build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
        verify(2, postRequestedFor(urlPathEqualTo(CONTACTS)));
    }

    @Test
    void createShouldFailEvenWithContinueWhenCredentialsAreRejected(WireMockRuntimeInfo info) {
        stubFor(post(urlPathEqualTo(CONTACTS)).willReturn(aResponse().withStatus(401)));

        var error = assertThrows(CreatioException.class, () -> create(info).from(rows(2)).errorMode(Property.ofValue(ErrorMode.CONTINUE)).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("HTTP 401"));
    }

    private Upsert.UpsertBuilder<?, ?> upsert(WireMockRuntimeInfo info, Object from, String... keys) {
        return Upsert.builder().id(IdUtils.create()).type(Upsert.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .odataVersion(Property.ofValue(ODataVersion.V3)).entity(Property.ofValue("Contact"))
            .errorMode(Property.ofValue(ErrorMode.CONTINUE)).from(from).keyFields(Property.ofValue(List.of(keys)));
    }

    @Test
    void upsertShouldLookUpWithOData3LiteralsThenPatchOrPostEachRow(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACTS)).withQueryParam("$filter", equalTo("(Email eq 'a@x.com') or (Email eq 'b@x.com')"))
            .willReturn(atom(feed(entry("<d:Id m:type=\"Edm.Guid\">" + TestSupport.GUID_1 + "</d:Id>", "<d:Email>A@X.com</d:Email>")))));
        stubFor(patch(urlPathEqualTo(KEY_1)).willReturn(aResponse().withStatus(204)));
        stubFor(post(urlPathEqualTo(CONTACTS)).willReturn(aResponse().withStatus(201).withHeader("Location", CONTACTS + "(guid'" + TestSupport.GUID_2 + "')")));
        var rows = List.<Map<String, Object>>of(Map.of("Email", "a@x.com", "GivenName", "Ann"), Map.of("Email", "b@x.com", "GivenName", "Bob"));

        var output = upsert(info, rows, "Email").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
        assertThat(output.getUpdated(), is(1));
        assertThat(output.getFailed(), is(0));
        verify(patchRequestedFor(urlPathEqualTo(KEY_1)).withRequestBody(equalToJson("{\"Email\":\"a@x.com\",\"GivenName\":\"Ann\"}")));
        verify(postRequestedFor(urlPathEqualTo(CONTACTS)).withRequestBody(equalToJson("{\"Email\":\"b@x.com\",\"GivenName\":\"Bob\"}")));
    }

    // unverified against Creatio docs: guid'...' literal in $filter, guessed from the value because $metadata is not served here
    @Test
    void upsertShouldGuessAGuidLiteralWhenMetadataIsUnavailable(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACTS)).withQueryParam("$filter", equalTo("(UsrExternalId eq guid'" + TestSupport.GUID_1 + "')")).willReturn(atom(feed())));
        stubFor(post(urlPathEqualTo(CONTACTS)).willReturn(aResponse().withStatus(201)));

        var output = upsert(info, List.of(Map.of("UsrExternalId", TestSupport.GUID_1)), "UsrExternalId").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
        verify(getRequestedFor(urlPathEqualTo(ROOT + "/$metadata")));
    }

    // unverified against Creatio docs: the EDMX shape of the OData 3 $metadata and datetime'...' literals
    @Test
    void upsertShouldFormatKeysFromTheOData3Metadata(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(ROOT + "/$metadata")).willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/xml").withBody("""
            <edmx:Edmx Version="1.0" xmlns:edmx="http://schemas.microsoft.com/ado/2007/06/edmx"><edmx:DataServices>
              <Schema Namespace="Terrasoft.Configuration" xmlns="http://schemas.microsoft.com/ado/2008/09/edm">
                <EntityType Name="Contact"><Property Name="UsrExternalId" Type="Edm.String"/><Property Name="UsrSyncedOn" Type="Edm.DateTime"/><Property Name="UsrAmount" Type="Edm.Decimal"/></EntityType>
                <EntityContainer Name="C"><EntitySet Name="ContactCollection" EntityType="Terrasoft.Configuration.Contact"/></EntityContainer>
              </Schema></edmx:DataServices></edmx:Edmx>""")));
        stubFor(get(urlPathEqualTo(CONTACTS)).withQueryParam("$filter",
                equalTo("(UsrExternalId eq '" + TestSupport.GUID_1 + "' and UsrSyncedOn eq datetime'2026-01-01T10:00:00' and UsrAmount eq 5.50M)"))
            .willReturn(atom(feed())));
        stubFor(post(urlPathEqualTo(CONTACTS)).willReturn(aResponse().withStatus(201)));

        var output = upsert(info, List.of(Map.of("UsrExternalId", TestSupport.GUID_1, "UsrSyncedOn", "2026-01-01T10:00:00Z", "UsrAmount", "5.50")),
            "UsrExternalId", "UsrSyncedOn", "UsrAmount").build().run(runContextFactory.of());

        assertThat(output.getCreated(), is(1));
    }

    private static String changed() {
        return feed(
            entry("<d:Id>1</d:Id>", "<d:Name>A</d:Name>", "<d:ModifiedOn m:type=\"Edm.DateTime\">2099-01-01T10:00:00</d:ModifiedOn>"),
            entry("<d:Id>2</d:Id>", "<d:Name>B</d:Name>", "<d:ModifiedOn m:type=\"Edm.DateTime\">2099-01-01T10:00:05.1234567</d:ModifiedOn>"));
    }

    // unverified against Creatio docs: datetime'...' literal on the watermark filter
    @Test
    void triggerShouldFilterOnADateTimeLiteralAndAdvanceTheWatermark(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo(CONTACTS)).willReturn(atom(changed())));
        var trigger = Trigger.builder().id(IdUtils.create()).type(Trigger.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .odataVersion(Property.ofValue(ODataVersion.V3)).entity(Property.ofValue("Contact")).interval(Duration.ofMinutes(5)).build();
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        assertThat(trigger.evaluate(ctx.getKey(), ctx.getValue()).isPresent(), is(false));

        var second = trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat(second.isPresent(), is(true));
        assertThat(String.valueOf(second.get().getTrigger().getVariables().get("size")), is("2"));
        verify(getRequestedFor(urlPathEqualTo(CONTACTS))
            .withQueryParam("$filter", matching("ModifiedOn ge datetime'\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?'"))
            .withQueryParam("$filter", notMatching(".*Z'.*"))
            .withQueryParam("$orderby", equalTo("ModifiedOn asc,Id")));
        var kv = ctx.getKey().getRunContext().namespaceKv(ctx.getValue().getNamespace());
        var stored = String.valueOf(kv.getValue(Trigger.watermarkKey(ctx.getValue().getFlowId(), trigger.getId())).get().value());
        assertThat(stored, containsString("2099-01-01T10:00:05.1234567Z"));

        assertThat("records at the watermark are not delivered twice", trigger.evaluate(ctx.getKey(), ctx.getValue()).isPresent(), is(false));
        assertThat(stored, not(containsString("datetime")));
    }
}
