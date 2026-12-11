package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import io.kestra.core.models.conditions.ConditionContext;
import io.kestra.core.models.flows.Flow;
import io.kestra.core.models.triggers.AbstractTrigger;
import io.kestra.core.models.triggers.TriggerContext;
import io.kestra.core.runners.DefaultRunContext;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.serializers.FileSerde;
import io.kestra.core.utils.IdUtils;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.time.ZonedDateTime;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.kestra.core.tenant.TenantService.MAIN_TENANT;

final class TestSupport {
    static final String ODATA = "/0/odata";
    static final String GUID_1 = "4c63c8fa-3ef2-4c1d-8a3b-0a0b9a6a1a11";
    static final String GUID_2 = "5d74d9fb-4f03-4d2e-9b4c-1b1c0b7b2b22";

    private TestSupport() {
    }

    static void stubToken() {
        WireMock.stubFor(post(urlPathEqualTo("/connect/token")).willReturn(okJson("""
            {"access_token":"test-token","expires_in":3600,"token_type":"Bearer"}
            """)));
    }

    static String url(WireMockRuntimeInfo info) {
        return info.getHttpBaseUrl();
    }

    static String batchResponse(int... statuses) {
        var items = new ArrayList<String>();
        for (var i = 0; i < statuses.length; i++) {
            var status = statuses[i];
            var body = status == 201 ? "{\"Id\":\"%s\"}".formatted(IdUtils.create()) : status >= 400 ? "{\"error\":{\"message\":\"Field is invalid\"}}" : "null";
            items.add("{\"id\":\"%d\",\"status\":%d,\"body\":%s}".formatted(i, status, body));
        }
        return "{\"responses\":[" + String.join(",", items) + "]}";
    }

    static URI storeIon(RunContext runContext, List<Map<String, Object>> rows) throws IOException {
        var file = runContext.workingDir().createTempFile(".ion");
        try (var out = new BufferedOutputStream(Files.newOutputStream(file))) {
            for (var row : rows) {
                FileSerde.write(out, row);
            }
        }
        return runContext.storage().putFile(file.toFile());
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> readIon(RunContext runContext, URI uri) throws IOException {
        try (var in = runContext.storage().getFile(uri)) {
            return FileSerde.readAll(in).map(item -> (Map<String, Object>) item).collectList().block();
        }
    }

    static Map.Entry<ConditionContext, TriggerContext> triggerContext(RunContextFactory runContextFactory, AbstractTrigger trigger) {
        var flow = Flow.builder()
            .namespace("io.kestra.plugin.creatio.test")
            .id(IdUtils.create())
            .tenantId(MAIN_TENANT)
            .revision(1)
            .build();
        var triggerContext = TriggerContext.builder()
            .triggerId(trigger.getId())
            .flowId(flow.getId())
            .tenantId(flow.getTenantId())
            .namespace(flow.getNamespace())
            .date(ZonedDateTime.now())
            .build();
        var runContext = runContextFactory.initializer()
            .forScheduler((DefaultRunContext) runContextFactory.of(flow, trigger), triggerContext, trigger);
        return new AbstractMap.SimpleEntry<>(ConditionContext.builder().runContext(runContext).flow(flow).build(), triggerContext);
    }
}
