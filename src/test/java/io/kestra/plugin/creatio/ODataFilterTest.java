package io.kestra.plugin.creatio;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ODataFilterTest {
    @Test
    void shouldQuoteTextAndDoubleQuotes() {
        assertThat(ODataFilter.literal("it's"), is("'it''s'"));
    }

    @Test
    void shouldLeaveNumbersBooleansGuidsAndDatesUnquoted() {
        assertThat(ODataFilter.literal(5), is("5"));
        assertThat(ODataFilter.literal(true), is("true"));
        assertThat(ODataFilter.literal(TestSupport.GUID_1), is(TestSupport.GUID_1));
        assertThat(ODataFilter.literal("2026-01-01T10:00:00Z"), is("2026-01-01T10:00:00Z"));
    }

    @Test
    void shouldBuildCompositeCondition() {
        assertThat(ODataFilter.keyCondition(new ODataV4Dialect(), List.of("A", "B"), Map.of("A", "x", "B", 2), Map.of()), is("(A eq 'x' and B eq 2)"));
    }

    @Test
    void shouldFormatLiteralsByEdmType() {
        assertThat(ODataFilter.literal(TestSupport.GUID_1, "Edm.String"), is("'" + TestSupport.GUID_1 + "'"));
        assertThat(ODataFilter.literal(5, "Edm.String"), is("'5'"));
        assertThat(ODataFilter.literal(TestSupport.GUID_1, "Edm.Guid"), is(TestSupport.GUID_1));
        assertThat(ODataFilter.literal("2026-01-01T10:00:00Z", "Edm.DateTimeOffset"), is("2026-01-01T10:00:00Z"));
        assertThat(ODataFilter.literal("5.50", "Edm.Decimal"), is("5.50"));
        assertThat(ODataFilter.literal(true, "Edm.Boolean"), is("true"));
    }

    @Test
    void shouldRejectValuesThatCouldBreakOutOfAnUnquotedLiteral() {
        assertThrows(IllegalArgumentException.class, () -> ODataFilter.literal("1 or true", "Edm.Int32"));
        assertThrows(IllegalArgumentException.class, () -> ODataFilter.literal("x or true", "Edm.Guid"));
        assertThrows(IllegalArgumentException.class, () -> ODataFilter.literal("2026-01-01 or true", "Edm.DateTimeOffset"));
    }

    @Test
    void shouldNormalizeNumbersAndCase() {
        assertThat(ODataFilter.normalize("5.0"), is(ODataFilter.normalize(5)));
        assertThat(ODataFilter.normalize("A@X.com"), is(ODataFilter.normalize("a@x.com")));
    }

    @Test
    void shouldAlwaysEndOrderByWithId() {
        assertThat(ODataPager.orderBy(null), is("Id"));
        assertThat(ODataPager.orderBy("Name desc"), is("Name desc,Id"));
        assertThat(ODataPager.orderBy("Name,Id desc"), is("Name,Id desc"));
    }
}
