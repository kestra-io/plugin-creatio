package io.kestra.plugin.creatio;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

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
        assertThat(ODataFilter.keyCondition(List.of("A", "B"), Map.of("A", "x", "B", 2)), is("(A eq 'x' and B eq 2)"));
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
