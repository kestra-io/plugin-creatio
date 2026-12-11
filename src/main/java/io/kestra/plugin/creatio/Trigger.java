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
import java.time.format.DateTimeParseException;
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
        With `odataVersion: V3` the watermark is sent as a `datetime'...'` literal in UTC. The watermark is kept in the namespace KV Store under `creatio_watermark_<flow id length>_<flow id>_<trigger id>`, so you can reset it by deleting that key. \
        The first poll only records the current time as watermark and starts nothing, so existing records are never replayed. \
        Each poll delivers at most `maxRecords` records (1,000 by default) and the rest comes with the next poll. The watermark moves forward only once an execution has been created, and the ids of the records found at the watermark are kept to avoid delivering them twice."""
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
    private static final int DEFAULT_MAX_RECORDS = 1_000;
    private static final int MAX_RECORDS_LIMIT = 100_000;
    private static final TypeReference<Map<String, Object>> STATE = new TypeReference<>() {
    };

    @Schema(title = "Interval", description = """
        Time between two polls. Defaults to 5 minutes.""")
    @Builder.Default
    @PluginProperty(group = "execution")
    private Duration interval = Duration.ofMinutes(5);

    @Schema(
        title = "Creatio base URL",
        description = """
            URL of the Creatio instance, for example `https://my-instance.creatio.com`. A trailing slash is ignored."""
    )
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> baseUrl;

    @Schema(
        title = "OData path",
        description = """
            Path of the OData service, relative to `baseUrl`. Defaults to `/0/odata` with `V4`, used by .NET Framework instances; instances running on .NET usually serve `/odata` instead. \
            Defaults to `/0/ServiceModel/EntityDataService.svc` with `V3`."""
    )
    @PluginProperty(group = "connection")
    private Property<String> odataPath;

    @Schema(
        title = "OData version",
        description = """
            Version of the Creatio OData service: `V4` (default) or `V3`. \
            `V3` talks to the legacy OData 3 service (Atom XML), where each row is written with its own request instead of a `$batch`, \
            and `entity` gets the `Collection` suffix. Filters, `orderBy` and `expand` must then use OData 3 syntax, for example `substringof('Acme', Name)` instead of `contains(Name, 'Acme')`."""
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<ODataVersion> odataVersion = Property.ofValue(ODataVersion.V4);

    @Schema(
        title = "Identity Service URL",
        description = """
            URL of the Creatio Identity Service, the value of the `OAuth20IdentityServerUrl` system setting. Required with `clientId`."""
    )
    @PluginProperty(group = "connection")
    private Property<String> identityServiceUrl;

    @Schema(
        title = "OAuth client ID",
        description = """
            Client ID for the OAuth 2.0 client credentials flow, which is the default authentication. Requests run as the technical user linked to the OAuth client, so its permissions limit what the trigger can read."""
    )
    @PluginProperty(group = "connection")
    private Property<String> clientId;

    @Schema(title = "OAuth client secret", description = """
        Client secret for the OAuth 2.0 client credentials flow.""")
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> clientSecret;

    @Schema(
        title = "Username",
        description = """
            User name for forms authentication. Used only when `clientId` is not set; mostly useful for on-site installations without an Identity Service."""
    )
    @PluginProperty(group = "connection")
    private Property<String> username;

    @Schema(title = "Password", description = """
        Password for forms authentication.""")
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> password;

    @Schema(title = "HTTP options", description = """
        Timeouts, proxy and TLS options of the HTTP client.""")
    @PluginProperty(group = "advanced")
    private HttpConfiguration options;

    @Schema(title = "Entity", description = """
        Name of the entity to poll, for example `Contact`. With `odataVersion: V3` the `Collection` suffix is added for you.""")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> entity;

    @Schema(title = "Filter", description = """
        Extra OData `$filter` expression, combined with the watermark condition using `and`.""")
    @PluginProperty(group = "processing")
    private Property<String> filter;

    @Schema(title = "Select", description = """
        Columns to return. `Id` and the watermark field are always added, because they are needed to track progress.""")
    @PluginProperty(group = "processing")
    private Property<List<String>> select;

    @Schema(
        title = "Watermark field",
        description = """
            Date-time column used to detect changes, ordered ascending. Defaults to `ModifiedOn`; choose another column for entities that have none."""
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    private Property<String> watermarkField = Property.ofValue("ModifiedOn");

    @Schema(title = "Fetch type", description = """
        `FETCH` returns the changed records inline in `rows`, which is bounded by `maxRecords`; `STORE` writes them to an ION file (`uri`), the better choice for wide records or large polls. Defaults to `FETCH`.""")
    @Builder.Default
    @PluginProperty(group = "destination")
    private Property<FetchType> fetchType = Property.ofValue(FetchType.FETCH);

    @Schema(
        title = "Max records",
        description = """
            Maximum number of records delivered by one poll, between 1 and 100,000. Defaults to 1,000. \
            When more records changed, the rest is delivered by the next poll, because the watermark only moves to the last delivered record."""
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    private Property<@Min(1) @Max(MAX_RECORDS_LIMIT) Integer> maxRecords = Property.ofValue(DEFAULT_MAX_RECORDS);

    @Schema(title = "Page size", description = """
        Number of records requested per page, between 1 and 20,000. Defaults to 1,000.""")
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

        var rMaxRecords = runContext.render(maxRecords).as(Integer.class).orElse(DEFAULT_MAX_RECORDS);
        if (rMaxRecords < 1 || rMaxRecords > MAX_RECORDS_LIMIT) {
            throw new IllegalArgumentException("`maxRecords` must be between 1 and " + MAX_RECORDS_LIMIT + ", got " + rMaxRecords);
        }
        var rFilter = runContext.render(filter).as(String.class).orElse(null);
        var rSelect = new ArrayList<>(runContext.render(select).asList(String.class));
        if (!rSelect.isEmpty()) {
            if (!rSelect.contains("Id")) {
                rSelect.add("Id");
            }
            if (!rSelect.contains(rField)) {
                rSelect.add(rField);
            }
        }

        var kv = runContext.namespaceKv(context.getNamespace());
        var key = watermarkKey(context.getFlowId(), getId());
        var stored = kv.getValue(key);

        try (var connection = CreatioConnection.open(runContext, this)) {
            if (stored.isEmpty()) {
                var rStart = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
                persist(kv, key, new Watermark(rStart, Set.of()));
                logger.info("First poll: watermark set to {}, no execution created", rStart);
                return Optional.empty();
            }
            var previous = parse(String.valueOf(stored.get().value()), key);

            var sink = new RowSink(runContext, rFetchType);
            var tracker = new Tracker(previous, rField);
            var skip = 0;
            while (sink.size() < rMaxRecords) {
                var condition = rField + " ge " + connection.dialect().dateTimeLiteral(tracker.current().value());
                if (StringUtils.isNotBlank(rFilter)) {
                    condition = "(" + condition + ") and (" + rFilter + ")";
                }
                var spec = new ODataPager.QuerySpec(condition, rSelect, null, rField + " asc", null, rPageSize);
                var page = ODataPager.page(connection, connection.collection(rEntity), spec, rPageSize, skip);

                var before = tracker.current().value();
                sink.accept(tracker.keepNew(page, rMaxRecords - (int) sink.size()));
                if (page.size() < rPageSize) {
                    break;
                }
                // Re-query from the newest value instead of skipping, so a change made while paging cannot hide a record;
                // $skip is only needed when a whole page sits on the same timestamp.
                skip = tracker.current().value().equals(before) ? skip + page.size() : 0;
            }
            if (tracker.ignored() > 0) {
                logger.warn("Ignored {} record(s) of {} whose '{}' is not a date-time with an offset such as 2026-01-01T10:00:00Z; choose a `watermarkField` of that type",
                    tracker.ignored(), rEntity, rField);
            }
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

    private static final class Tracker {
        private final String field;
        private String value;
        private Instant instant;
        private final Set<String> ids;
        private int ignored;

        Tracker(Watermark previous, String field) {
            this.field = field;
            this.value = previous.value();
            this.instant = OffsetDateTime.parse(previous.value()).toInstant();
            this.ids = new LinkedHashSet<>(previous.ids());
        }

        List<Map<String, Object>> keepNew(List<Map<String, Object>> rows, int limit) {
            var kept = new ArrayList<Map<String, Object>>();
            for (var row : rows) {
                if (kept.size() >= limit) {
                    break;
                }
                var rowValue = row.get(field) == null ? null : String.valueOf(row.get(field));
                var rowInstant = parseInstant(rowValue);
                if (rowInstant == null) {
                    ignored++;
                    continue;
                }
                var id = String.valueOf(row.get("Id"));
                var comparison = rowInstant.compareTo(instant);
                if (comparison < 0 || (comparison == 0 && ids.contains(id))) {
                    continue;
                }
                kept.add(row);
                if (comparison > 0) {
                    value = rowValue;
                    instant = rowInstant;
                    ids.clear();
                }
                ids.add(id);
            }
            return kept;
        }

        int ignored() {
            return ignored;
        }

        Watermark current() {
            return new Watermark(value, new LinkedHashSet<>(ids));
        }

        private static Instant parseInstant(String text) {
            try {
                return text == null ? null : OffsetDateTime.parse(text).toInstant();
            } catch (DateTimeParseException e) {
                return null;
            }
        }
    }

    static String watermarkKey(String flowId, String triggerId) {
        return "creatio_watermark_" + flowId.length() + "_" + flowId + "_" + triggerId;
    }

    @SuppressWarnings("unchecked")
    private static Watermark parse(String json, String key) throws Exception {
        var state = JacksonMapper.ofJson().readValue(json, STATE);
        var value = String.valueOf(state.get("watermark"));
        try {
            OffsetDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("The watermark '" + value + "' stored in the namespace KV Store under '" + key
                + "' is not an ISO-8601 date-time. Delete that key to restart from the current time", e);
        }
        return new Watermark(value, new LinkedHashSet<>((List<String>) state.getOrDefault("ids", List.of())));
    }

    private static void persist(KVStore kv, String key, Watermark watermark) throws Exception {
        var json = JacksonMapper.ofJson().writeValueAsString(Map.of("watermark", watermark.value(), "ids", watermark.ids()));
        kv.put(key, new KVValueAndMetadata(new KVMetadata(null, (Instant) null), json));
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Rows", description = """
            Records that changed since the previous poll. Set with `FETCH` only.""")
        private final List<Map<String, Object>> rows;

        @Schema(title = "URI", description = """
            URI of the ION file holding the changed records. Set with `STORE` only.""")
        private final URI uri;

        @Schema(title = "Size", description = """
            Number of records that changed.""")
        private final Long size;
    }
}
