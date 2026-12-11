package io.kestra.plugin.creatio;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ODataV3DialectTest {
    private final ODataDialect dialect = ODataVersion.V3.dialect();

    private static String entry(String... properties) {
        return "<entry><id>x</id><content type=\"application/xml\"><m:properties>" + String.join("", properties) + "</m:properties></content></entry>";
    }

    private static String feed(String body) {
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:d="http://schemas.microsoft.com/ado/2007/08/dataservices" xmlns:m="http://schemas.microsoft.com/ado/2007/08/dataservices/metadata">
            %s
            </feed>""".formatted(body);
    }

    // unverified against Creatio docs: Atom shape of a feed, standard WCF Data Services output
    @Test
    void shouldParseTypedAndNullPropertiesLikeTheJsonRead() {
        var page = AtomFeed.parse(feed(entry(
            "<d:Id m:type=\"Edm.Guid\">" + TestSupport.GUID_1 + "</d:Id>",
            "<d:Name>Ada &amp; Co</d:Name>",
            "<d:Age m:type=\"Edm.Int32\">36</d:Age>",
            "<d:Big m:type=\"Edm.Int64\">9007199254740993</d:Big>",
            "<d:Score m:type=\"Edm.Decimal\">12.50</d:Score>",
            "<d:Ratio m:type=\"Edm.Double\">0.5</d:Ratio>",
            "<d:Active m:type=\"Edm.Boolean\">true</d:Active>",
            "<d:ModifiedOn m:type=\"Edm.DateTime\">2026-01-01T10:00:00.1234567</d:ModifiedOn>",
            "<d:Offset m:type=\"Edm.DateTimeOffset\">2026-01-01T10:00:00+02:00</d:Offset>",
            "<d:Phone m:type=\"Edm.String\" m:null=\"true\" />",
            "<d:Empty></d:Empty>")));

        var row = page.rows().getFirst();
        assertThat(row.get("Id"), is(TestSupport.GUID_1));
        assertThat(row.get("Name"), is("Ada & Co"));
        assertThat(row.get("Age"), is(36));
        assertThat(row.get("Big"), is(9007199254740993L));
        assertThat(row.get("Score"), is(new BigDecimal("12.50")));
        assertThat(row.get("Ratio"), is(0.5));
        assertThat(row.get("Active"), is(true));
        assertThat(row.get("ModifiedOn"), is("2026-01-01T10:00:00.1234567Z"));
        assertThat(row.get("Offset"), is("2026-01-01T10:00:00+02:00"));
        assertThat(row.containsKey("Phone"), is(true));
        assertThat(row.get("Phone"), nullValue());
        assertThat(row.get("Empty"), is(""));
        assertThat(page.nextLink(), nullValue());
    }

    @Test
    void shouldReadNextLinkOfTheFeedOnlyAndIgnoreInlineEntries() {
        var inline = "<entry><id>a</id><link rel=\"related\" href=\"x\"><m:inline><feed><entry><content><m:properties><d:Name>nested</d:Name></m:properties></content></entry>"
            + "<link rel=\"next\" href=\"nested-next\"/></feed></m:inline></link><content><m:properties><d:Id>1</d:Id></m:properties></content></entry>";
        var page = AtomFeed.parse(feed(inline + "<link rel=\"next\" href=\"ContactCollection?$skip=1\"/>"));

        assertThat(page.rows(), is(List.of(Map.of("Id", "1"))));
        assertThat(page.nextLink(), is("ContactCollection?$skip=1"));
    }

    @Test
    void shouldParseASingleEntryDocument() {
        var page = AtomFeed.parse("""
            <entry xmlns="http://www.w3.org/2005/Atom" xmlns:d="http://schemas.microsoft.com/ado/2007/08/dataservices" xmlns:m="http://schemas.microsoft.com/ado/2007/08/dataservices/metadata">
              <content><m:properties><d:Id m:type="Edm.Guid">%s</d:Id></m:properties></content>
            </entry>""".formatted(TestSupport.GUID_1));

        assertThat(page.rows().getFirst().get("Id"), is(TestSupport.GUID_1));
    }

    @Test
    void shouldNotResolveExternalEntities() {
        var xml = "<!DOCTYPE feed [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>" + feed(entry("<d:Name>&xxe;</d:Name>"));

        assertThrows(CreatioException.class, () -> AtomFeed.parse(xml));
    }

    @Test
    void shouldRejectMalformedXml() {
        assertThrows(CreatioException.class, () -> AtomFeed.parse("<feed><entry>"));
    }

    @Test
    void shouldAddCollectionSuffixOnce() {
        assertThat(dialect.collection("Contact"), is("ContactCollection"));
        assertThat(dialect.collection("ContactCollection"), is("ContactCollection"));
        assertThat(dialect.recordPath("ContactCollection", TestSupport.GUID_1), is("ContactCollection(guid'" + TestSupport.GUID_1 + "')"));
    }

    // unverified against Creatio docs: $filter literals of OData 3 (guid'', datetime'', M and L suffixes)
    @Test
    void shouldFormatLiteralsByEdmType() {
        assertThat(dialect.literal("it's", "Edm.String"), is("'it''s'"));
        assertThat(dialect.literal(TestSupport.GUID_1, "Edm.Guid"), is("guid'" + TestSupport.GUID_1 + "'"));
        assertThat(dialect.literal("2026-01-01T10:00:00Z", "Edm.DateTime"), is("datetime'2026-01-01T10:00:00'"));
        assertThat(dialect.literal("2026-01-01T12:00:00.5+02:00", "Edm.DateTime"), is("datetime'2026-01-01T10:00:00.5'"));
        assertThat(dialect.literal("2026-01-01T10:00:00", "Edm.DateTime"), is("datetime'2026-01-01T10:00:00'"));
        assertThat(dialect.literal("2026-01-01T10:00:00+02:00", "Edm.DateTimeOffset"), is("datetimeoffset'2026-01-01T10:00:00+02:00'"));
        assertThat(dialect.literal("5.50", "Edm.Decimal"), is("5.50M"));
        assertThat(dialect.literal(7, "Edm.Int64"), is("7L"));
        assertThat(dialect.literal(7, "Edm.Int32"), is("7"));
        assertThat(dialect.literal(true, "Edm.Boolean"), is("true"));
    }

    @Test
    void shouldGuessLiteralsFromTheValueWithoutAType() {
        assertThat(dialect.literal("a"), is("'a'"));
        assertThat(dialect.literal(5), is("5"));
        assertThat(dialect.literal(5L), is("5L"));
        assertThat(dialect.literal(new BigDecimal("1.5")), is("1.5M"));
        assertThat(dialect.literal(TestSupport.GUID_1), is("guid'" + TestSupport.GUID_1 + "'"));
        assertThat(dialect.literal("2026-01-01T10:00:00Z"), is("datetime'2026-01-01T10:00:00'"));
    }

    @Test
    void shouldRejectValuesThatCouldBreakOutOfAnUnquotedLiteral() {
        assertThrows(IllegalArgumentException.class, () -> dialect.literal("1 or true", "Edm.Int32"));
        assertThrows(IllegalArgumentException.class, () -> dialect.literal("x') or true or ('", "Edm.Guid"));
        assertThrows(IllegalArgumentException.class, () -> dialect.literal("2026-01-01 or true", "Edm.DateTime"));
        assertThrows(IllegalArgumentException.class, () -> dialect.literal("2026-01-01T10:00:00", "Edm.DateTimeOffset"));
    }

    @Test
    void shouldFormatTheWatermarkAsDateTimeLiteralInUtc() {
        assertThat(dialect.dateTimeLiteral("2026-01-01T10:00:00Z"), is("datetime'2026-01-01T10:00:00'"));
        assertThat(dialect.dateTimeLiteral("2026-01-01T12:00:00.1234567+02:00"), is("datetime'2026-01-01T10:00:00.1234567'"));
        assertThat(ODataVersion.V4.dialect().dateTimeLiteral("2026-01-01T10:00:00Z"), is("2026-01-01T10:00:00Z"));
    }

    @Test
    void shouldExtractErrorMessagesFromXmlAndJson() {
        assertThat(dialect.errorMessage("<error xmlns=\"http://schemas.microsoft.com/ado/2007/08/dataservices/metadata\"><code></code><message xml:lang=\"en-US\">Bad value</message></error>"), is("Bad value"));
        assertThat(dialect.errorMessage("{\"error\":{\"code\":\"\",\"message\":{\"lang\":\"en-US\",\"value\":\"Verbose bad\"}}}"), is("Verbose bad"));
        assertThat(dialect.errorMessage("plain text"), is("plain text"));
        assertThat(dialect.errorMessage(null), containsString("No error detail"));
    }

    // unverified against Creatio docs: the EDMX shape of the OData 3 $metadata, standard WCF Data Services output
    @Test
    void shouldReadFieldTypesFromAnOData3Metadata() throws Exception {
        var xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <edmx:Edmx Version="1.0" xmlns:edmx="http://schemas.microsoft.com/ado/2007/06/edmx">
              <edmx:DataServices xmlns:m="http://schemas.microsoft.com/ado/2007/08/dataservices/metadata" m:DataServiceVersion="3.0">
                <Schema Namespace="Terrasoft.Configuration" xmlns="http://schemas.microsoft.com/ado/2008/09/edm">
                  <EntityType Name="Contact"><Key><PropertyRef Name="Id"/></Key>
                    <Property Name="Id" Type="Edm.Guid" Nullable="false"/><Property Name="ModifiedOn" Type="Edm.DateTime"/><Property Name="Name" Type="Edm.String"/>
                  </EntityType>
                  <EntityContainer Name="Container"><EntitySet Name="ContactCollection" EntityType="Terrasoft.Configuration.Contact"/></EntityContainer>
                </Schema>
              </edmx:DataServices>
            </edmx:Edmx>""";

        var types = EdmMetadata.fieldTypes(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), "ContactCollection");

        assertThat(types, is(Map.of("Id", "Edm.Guid", "ModifiedOn", "Edm.DateTime", "Name", "Edm.String")));
    }
}
