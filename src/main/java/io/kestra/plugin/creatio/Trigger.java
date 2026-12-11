package io.kestra.plugin.creatio;

import com.fasterxml.jackson.core.type.TypeReference;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.conditions.ConditionContext;
import io.kestra.core.models.executions.Execution;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.models.triggers.AbstractTrigger;
import io.kestra.core.models.triggers.PollingTriggerInterface;
import io.kestra.core.models.triggers.TriggerContext;
import io.kestra.core.models.triggers.TriggerOutput;
import io.kestra.core.models.triggers.TriggerService;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.storages.kv.KVMetadata;
import io.kestra.core.storages.kv.KVStore;
import io.kestra.core.storages.kv.KVValueAndMetadata;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Trigger a flow when Creatio records change",
    description = """
        Polls an OData collection for records whose `watermarkField` (`ModifiedOn` by default) is at or after the last watermark, and starts one execution with all of them. \
        The watermark is kept in the namespace KV Store under `creatio_watermark_<flow id length>_<flow id>_<trigger id>`, so you can reset it by deleting that key. \
        The first poll only records the current time as watermark and starts nothing, so existing records are never replayed. \
        The watermark moves forward only once an execution has been created, and the ids of the records found at the watermark are kept to avoid delivering them twice."""
)
@Plugin(
    examples = {
        @Example(
            title = "React when a Creatio contact is modified",
            full = true,
            code = """
                id: creatio_contact_changed
                namespace: company.team

                triggers:
                  - id: on_contact_change
                    type: io.kestra.plugin.creatio.Trigger
                    baseUrl: "{{ secret('CREATIO_URL') }}"
                    identityServiceUrl: "{{ secret('CREATIO_IDENTITY_URL') }}"
                    clientId: "{{ secret('CREATIO_CLIENT_ID') }}"
                    clientSecret: "{{ secret('CREATIO_CLIENT_SECRET') }}"
                    entity: Contact
                    interval: PT5M

                tasks:
                  - id: handle_event
                    type: io.kestra.plugin.core.log.Log
                    message: "{{ trigger.size }} contacts changed"
                """
        )
    }
)
public class Trigger extends AbstractTrigger implements PollingTriggerInterface, TriggerOutput<Trigger.Output>, CreatioConnectionInterface {
    private static final TypeReference<Map<String, Object>> STATE = new TypeReference<>() {
    };

    @Schema(title = "Interval", description = "Time between two polls. Defaults to 5 minutes.")
    @Builder.Default
    @PluginProperty(group = "execution")
    private Duration interval = Duration.ofMinutes(5);

    @Schema(
        title = "Creatio base URL",
        description = "URL of the Creatio instance, for example `https://my-instance.creatio.com`. A trailing slash is ignored."
    )
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> baseUrl;

    @Schema(
        title = "OData path",
        description = """
            Path of the OData 4 service, relative to `baseUrl`. Defaults to `/0/odata`, used by .NET Framework instances. \
            Instances running on .NET usually serve `/odata` instead."""
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<String> odataPath = Property.ofValue(CreatioConnection.DEFAULT_ODATA_PATH);

    @Schema(
        title = "Identity Service URL",
        description = "URL of the Creatio Identity Service, the value of the `OAuth20IdentityServerUrl` system setting. Required with `clientId`."
    )
    @PluginProperty(group = "connection")
    private Property<String> identityServiceUrl;

    @Schema(
        title = "OAuth client ID",
        description = "Client ID for the OAuth 2.0 client credentials flow, which is the default authentication. Requests run as the technical user linked to the OAuth client, so its permissions limit what the trigger can read."
    )
    @PluginProperty(group = "connection")
    private Property<String> clientId;

    @Schema(title = "OAuth client secret", description = "Client secret for the OAuth 2.0 client credentials flow.")
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> clientSecret;

    @Schema(
        title = "Username",
        description = "User name for forms authentication. Used only when `clientId` is not set; mostly useful for on-site installations without an Identity Service."
    )
    @PluginProperty(group = "connection")
    private Property<String> username;

    @Schema(title = "Password", description = "Password for forms authentication.")
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> password;

    @Schema(title = "HTTP options", description = "Timeouts, proxy and TLS options of the HTTP client.")
    @PluginProperty(group = "advanced")
    private HttpConfiguration options;

    @Schema(title = "Entity", description = "Name of the OData collection to poll, for example `Contact`.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> entity;

    @Schema(title = "Filter", description = "Extra OData `$filter` expression, combined with the watermark condition using `and`.")
    @PluginProperty(group = "processing")
    private Property<String> filter;

    @Schema(title = "Select", description = "Columns to return. `Id` and the watermark field are always added, because they are needed to track progress.")
    @PluginProperty(group = "processing")
    private Property<List<String>> select;

    @Schema(
        title = "Watermark field",
        description = "Date-time column used to detect changes, ordered ascending. Defaults to `ModifiedOn`; choose another column for entities that have none."
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    private Property<String> watermarkField = Property.ofValue("ModifiedOn");

    @Schema(title = "Fetch type", description = "`FETCH` returns the changed records in `rows`; `STORE` writes them to an ION file (`uri`). Defaults to `FETCH`.")
    @Builder.Default
    @PluginProperty(group = "destination")
    private Property<FetchType> fetchType = Property.ofValue(FetchType.FETCH);

    @Schema(title = "Page size", description = "Number of records requested per page, between 1 and 20,000. Defaults to 1,000.")
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<@Min(1) @Max(ODataPager.MAX_PAGE_SIZE) Integer> pageSize = Property.ofValue(ODataPager.DEFAULT_PAGE_SIZE);

    @Override
    public Optional<Execution> evaluate(ConditionContext conditionContext, TriggerContext context) throws Exception {
        var runContext = conditionContext.getRunContext();
        var logger = runContext.logger();

        var rEntity = CreatioConnection.validEntity(runContext.render(entity).as(String.class).orElse(null));
        var rField = runContext.render(watermarkField).as(String.class).orElse("ModifiedOn");
        var rFetchType = runContext.render(fetchType).as(FetchType.class).orElse(FetchType.FETCH);
        if (rFetchType != FetchType.FETCH && rFetchType != FetchType.STORE) {
            throw new IllegalArgumentException("A trigger supports `fetchType` FETCH or STORE only, got " + rFetchType);
        }
        var rPageSize = runContext.render(pageSize).as(Integer.class).orElse(ODataPager.DEFAULT_PAGE_SIZE);
        if (rPageSize < 1 || rPageSize > ODataPager.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("`pageSize` must be between 1 and " + ODataPager.MAX_PAGE_SIZE + ", got " + rPageSize);
        }

        var kv = runContext.namespaceKv(context.getNamespace());
        var key = watermarkKey(context.getFlowId(), getId());
        var stored = kv.getValue(key);

        try (var connection = CreatioConnection.open(runContext, this)) {
            if (stored.isEmpty()) {
                var start = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
                persist(kv, key, new Watermark(start, Set.of()));
                logger.info("First poll: watermark set to {}, no execution created", start);
                return Optional.empty();
            }
            var previous = parse(String.valueOf(stored.get().value()));

            var condition = rField + " ge " + previous.value();
            var rFilter = runContext.render(filter).as(String.class).orElse(null);
            if (StringUtils.isNotBlank(rFilter)) {
                condition = "(" + condition + ") and (" + rFilter + ")";
            }
            var rSelect = new ArrayList<>(runContext.render(select).asList(String.class));
            if (!rSelect.isEmpty()) {
                if (!rSelect.contains("Id")) {
                    rSelect.add("Id");
                }
                if (!rSelect.contains(rField)) {
                    rSelect.add(rField);
                }
            }
            var spec = new ODataPager.QuerySpec(condition, rSelect, null, rField + " asc", null, rPageSize);

            var sink = new RowSink(runContext, rFetchType);
            var tracker = new Tracker(previous, rField);
            ODataPager.read(connection, rEntity, spec, rows -> sink.accept(tracker.keepNew(rows)));
            if (sink.size() == 0) {
                return Optional.empty();
            }

            logger.info("{} record(s) of {} changed since {}", sink.size(), rEntity, previous.value());
            var output = Output.builder().rows(sink.rows()).uri(sink.uri()).size(sink.size()).build();
            var execution = TriggerService.generateExecution(this, conditionContext, context, output);
            persist(kv, key, tracker.current());
            return Optional.of(execution);
        }
    }

    record Watermark(String value, Set<String> ids) {
    }

    /**
     * Drops records already delivered at the watermark and moves the watermark to the newest value seen.
     */
    private static final class Tracker {
        private final String field;
        private String value;
        private final Set<String> ids;

        Tracker(Watermark previous, String field) {
            this.field = field;
            this.value = previous.value();
            this.ids = new LinkedHashSet<>(previous.ids());
        }

        List<Map<String, Object>> keepNew(List<Map<String, Object>> rows) {
            var kept = new ArrayList<Map<String, Object>>();
            for (var row : rows) {
                var rowValue = row.get(field) == null ? null : String.valueOf(row.get(field));
                var id = String.valueOf(row.get("Id"));
                if (rowValue == null) {
                    continue;
                }
                var comparison = compare(rowValue, value);
                if (comparison < 0 || (comparison == 0 && ids.contains(id))) {
                    continue;
                }
                kept.add(row);
                if (comparison > 0) {
                    value = rowValue;
                    ids.clear();
                }
                ids.add(id);
            }
            return kept;
        }

        Watermark current() {
            return new Watermark(value, ids);
        }

        private static int compare(String left, String right) {
            try {
                return OffsetDateTime.parse(left).toInstant().compareTo(OffsetDateTime.parse(right).toInstant());
            } catch (RuntimeException e) {
                return left.compareTo(right);
            }
        }
    }

    static String watermarkKey(String flowId, String triggerId) {
        return "creatio_watermark_" + flowId.length() + "_" + flowId + "_" + triggerId;
    }

    @SuppressWarnings("unchecked")
    private static Watermark parse(String json) throws Exception {
        var state = JacksonMapper.ofJson().readValue(json, STATE);
        return new Watermark(String.valueOf(state.get("watermark")), new LinkedHashSet<>((List<String>) state.getOrDefault("ids", List.of())));
    }

    private static void persist(KVStore kv, String key, Watermark watermark) throws Exception {
        var json = JacksonMapper.ofJson().writeValueAsString(Map.of("watermark", watermark.value(), "ids", watermark.ids()));
        kv.put(key, new KVValueAndMetadata(new KVMetadata(null, (Instant) null), json));
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Rows", description = "Records that changed since the previous poll. Set with `FETCH` only.")
        private final List<Map<String, Object>> rows;

        @Schema(title = "URI", description = "URI of the ION file holding the changed records. Set with `STORE` only.")
        private final URI uri;

        @Schema(title = "Size", description = "Number of records that changed.")
        private final Long size;
    }
}
