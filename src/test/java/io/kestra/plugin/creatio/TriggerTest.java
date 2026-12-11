package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.utils.Await;
import io.kestra.core.utils.TestsUtils;
import org.slf4j.event.Level;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.storages.kv.KVMetadata;
import io.kestra.core.storages.kv.KVValueAndMetadata;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class TriggerTest {
    private static final String CHANGED = """
        {"value":[
          {"Id":"1","Name":"A","ModifiedOn":"2099-01-01T10:00:00Z"},
          {"Id":"2","Name":"B","ModifiedOn":"2099-01-01T10:00:05Z"}
        ]}""";

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    @BeforeEach
    void setUp() {
        TestSupport.stubToken();
    }

    private Trigger trigger(WireMockRuntimeInfo info) {
        return builder(info).build();
    }

    private Trigger.TriggerBuilder<?, ?> builder(WireMockRuntimeInfo info) {
        return Trigger.builder().id(IdUtils.create()).type(Trigger.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .entity(Property.ofValue("Contact")).interval(Duration.ofMinutes(5));
    }

    @Test
    void firstPollSetsWatermarkWithoutEmitting(WireMockRuntimeInfo info) throws Exception {
        var trigger = trigger(info);
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);

        var result = trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat(result.isPresent(), is(false));
        var kv = ctx.getKey().getRunContext().namespaceKv(ctx.getValue().getNamespace());
        assertThat(kv.getValue(Trigger.watermarkKey(ctx.getValue().getFlowId(), trigger.getId())).isPresent(), is(true));
        verify(0, getRequestedFor(urlPathEqualTo("/0/odata/Contact")));
    }

    @Test
    void laterPollEmitsChangesAdvancesWatermarkAndDoesNotRedeliver(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson(CHANGED)));
        var trigger = trigger(info);
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        trigger.evaluate(ctx.getKey(), ctx.getValue());

        var second = trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat(second.isPresent(), is(true));
        assertThat(String.valueOf(second.get().getTrigger().getVariables().get("size")), is("2"));
        var kv = ctx.getKey().getRunContext().namespaceKv(ctx.getValue().getNamespace());
        var stored = String.valueOf(kv.getValue(Trigger.watermarkKey(ctx.getValue().getFlowId(), trigger.getId())).get().value());
        assertThat(stored, containsString("2099-01-01T10:00:05Z"));
        verify(getRequestedFor(urlPathEqualTo("/0/odata/Contact"))
            .withQueryParam("$orderby", matching("ModifiedOn asc,Id"))
            .withQueryParam("$filter", matching("ModifiedOn ge \\d{4}-.*")));

        var third = trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat("records at the watermark are not delivered twice", third.isPresent(), is(false));
    }

    private static String row(String id, String modifiedOn) {
        return "{\"Id\":\"%s\",\"Name\":\"n%s\",\"ModifiedOn\":\"%s\"}".formatted(id, id, modifiedOn);
    }

    private void stubPage(String ge, String... rows) {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$filter", equalTo("ModifiedOn ge " + ge))
            .willReturn(okJson("{\"value\":[" + String.join(",", rows) + "]}")));
    }

    @Test
    void shouldPageByWatermarkInsteadOfSkipSoAChangeBetweenPagesCannotHideRecords(WireMockRuntimeInfo info) throws Exception {
        var t = "2099-01-01T10:00:0";
        // record 1 is modified while the trigger is paging, which shifts every later row up by one position
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$filter", matching("ModifiedOn ge 20\\d\\d-.*")).atPriority(10)
            .willReturn(okJson("{\"value\":[" + row("1", t + "0Z") + "," + row("2", t + "1Z") + "]}")));
        stubPage(t + "1Z", row("2", t + "1Z"), row("3", t + "2Z"));
        stubPage(t + "2Z", row("3", t + "2Z"), row("4", t + "3Z"));
        stubPage(t + "3Z", row("4", t + "3Z"), row("1", t + "9Z"));
        stubPage(t + "9Z", row("1", t + "9Z"));
        var trigger = builder(info).pageSize(Property.ofValue(2)).build();
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        trigger.evaluate(ctx.getKey(), ctx.getValue());

        var result = trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat(result.isPresent(), is(true));
        var rows = (List<Map<String, Object>>) result.get().getTrigger().getVariables().get("rows");
        assertThat(rows.stream().map(r -> r.get("Id")).toList(), is(List.of("1", "2", "3", "4", "1")));
        verify(0, getRequestedFor(urlPathEqualTo("/0/odata/Contact")).withQueryParam("$skip", matching(".*")));
    }

    @Test
    void shouldStoreChangedRecordsWithFetchTypeStore(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson(CHANGED)));
        var trigger = builder(info).fetchType(Property.ofValue(FetchType.STORE)).build();
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        trigger.evaluate(ctx.getKey(), ctx.getValue());

        var result = trigger.evaluate(ctx.getKey(), ctx.getValue());

        var variables = result.get().getTrigger().getVariables();
        assertThat(String.valueOf(variables.get("size")), is("2"));
        assertThat(variables.get("rows"), nullValue());
        assertThat(TestSupport.readIon(ctx.getKey().getRunContext(), URI.create(String.valueOf(variables.get("uri")))), hasSize(2));
    }

    @Test
    void shouldDeliverAtMostMaxRecordsPerPollAndTheRestOnTheNext(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson(CHANGED)));
        var trigger = builder(info).maxRecords(Property.ofValue(1)).build();
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        trigger.evaluate(ctx.getKey(), ctx.getValue());

        var first = trigger.evaluate(ctx.getKey(), ctx.getValue());
        var second = trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat(String.valueOf(first.get().getTrigger().getVariables().get("size")), is("1"));
        assertThat(String.valueOf(second.get().getTrigger().getVariables().get("size")), is("1"));
        assertThat(trigger.evaluate(ctx.getKey(), ctx.getValue()).isPresent(), is(false));
    }

    @Test
    void shouldRejectStoredWatermarkThatIsNotADateTime(WireMockRuntimeInfo info) throws Exception {
        var trigger = trigger(info);
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        var kv = ctx.getKey().getRunContext().namespaceKv(ctx.getValue().getNamespace());
        kv.put(Trigger.watermarkKey(ctx.getValue().getFlowId(), trigger.getId()),
            new KVValueAndMetadata(new KVMetadata(null, (Instant) null), "{\"watermark\":\"2020-01-01T00:00:00Z or true\",\"ids\":[]}"));

        var error = assertThrows(IllegalStateException.class, () -> trigger.evaluate(ctx.getKey(), ctx.getValue()));

        assertThat(error.getMessage(), containsString("Delete that key"));
        verify(0, getRequestedFor(urlPathEqualTo("/0/odata/Contact")));
    }

    @Test
    void shouldIgnoreRowsWhoseWatermarkIsNotADateTimeAndWarnOnce(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[{\"Id\":\"1\",\"ModifiedOn\":\"2026-01-01T10:00:00\"},{\"Id\":\"2\",\"ModifiedOn\":\"not a date\"}]}")));
        var trigger = trigger(info);
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        trigger.evaluate(ctx.getKey(), ctx.getValue());
        var logs = new CopyOnWriteArrayList<LogEntry>();
        TestsUtils.receive(logQueue, entry -> logs.add(entry.getLeft()));

        assertThat(trigger.evaluate(ctx.getKey(), ctx.getValue()).isPresent(), is(false));

        Await.until(() -> logs.stream().anyMatch(entry -> entry.getLevel() == Level.WARN), Duration.ofMillis(50), Duration.ofSeconds(5));
        var warnings = logs.stream().filter(entry -> entry.getLevel() == Level.WARN).map(LogEntry::getMessage).toList();
        assertThat(warnings, hasSize(1));
        assertThat(warnings.getFirst(), containsString("Ignored 2 record(s)"));
        assertThat(warnings.getFirst(), containsString("'ModifiedOn'"));
        assertThat(warnings.getFirst(), containsString("date-time with an offset"));
    }

    @Test
    void emptyPollReturnsNoExecution(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[]}")));
        var trigger = trigger(info);
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat(trigger.evaluate(ctx.getKey(), ctx.getValue()).isPresent(), is(false));
    }
}
