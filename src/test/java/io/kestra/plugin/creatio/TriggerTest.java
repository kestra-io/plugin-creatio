package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;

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

    @BeforeEach
    void setUp() {
        TestSupport.stubToken();
    }

    private Trigger trigger(WireMockRuntimeInfo info) {
        return Trigger.builder().id(IdUtils.create()).type(Trigger.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info))).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value"))
            .entity(Property.ofValue("Contact")).interval(Duration.ofMinutes(5)).build();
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

    @Test
    void emptyPollReturnsNoExecution(WireMockRuntimeInfo info) throws Exception {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[]}")));
        var trigger = trigger(info);
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);
        trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertThat(trigger.evaluate(ctx.getKey(), ctx.getValue()).isPresent(), is(false));
    }
}
