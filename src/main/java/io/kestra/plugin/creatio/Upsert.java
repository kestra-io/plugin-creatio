package io.kestra.plugin.creatio;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Data;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Create or update Creatio records from rows",
    description = """
        OData has no upsert by alternate key, so for each chunk of rows the task first looks up existing records with one `$filter` query on `keyFields`, \
        then sends a single `$batch`: `PATCH` for rows that match one record and `POST` for rows that match none. \
        With `odataVersion: V3` there is no `$batch`: each row is its own `PATCH` or `POST` request.

        A row is reported as failed, never written, when a key field is missing or null, when its key matches more than one record, \
        or when another row of the same chunk has the same key.

        Key values are formatted from the column types read once per run from `$metadata` (text quoted; GUID, date-time, date, boolean and numbers unquoted and validated). \
        If `$metadata` cannot be read, the type is guessed from the value."""
)
@Plugin(
    examples = {
        @Example(
            title = "Sync Snowflake rows into Creatio contacts every night",
            full = true,
            code = """
                id: snowflake_to_creatio
                namespace: company.team

                tasks:
                  - id: extract
                    type: io.kestra.plugin.jdbc.snowflake.Query
                    url: "jdbc:snowflake://{{ secret('SNOWFLAKE_ACCOUNT') }}.snowflakecomputing.com"
                    username: "{{ secret('SNOWFLAKE_USERNAME') }}"
                    password: "{{ secret('SNOWFLAKE_PASSWORD') }}"
                    sql: SELECT email, first_name, last_name, phone FROM crm.contacts_to_sync
                    fetchType: STORE

                  - id: upsert_contacts
                    type: io.kestra.plugin.creatio.Upsert
                    baseUrl: "{{ secret('CREATIO_URL') }}"
                    identityServiceUrl: "{{ secret('CREATIO_IDENTITY_URL') }}"
                    clientId: "{{ secret('CREATIO_CLIENT_ID') }}"
                    clientSecret: "{{ secret('CREATIO_CLIENT_SECRET') }}"
                    entity: Contact
                    from: "{{ outputs.extract.uri }}"
                    keyFields:
                      - Email
                    mapping:
                      EMAIL: Email
                      FIRST_NAME: GivenName
                      LAST_NAME: Surname
                      PHONE: MobilePhone
                    errorMode: CONTINUE

                triggers:
                  - id: nightly
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 2 * * *"
                """
        )
    }
)
public class Upsert extends AbstractWriteTask implements RunnableTask<Upsert.Output>, Data.From {
    private static final int MAX_LOOKUP_ENCODED_LENGTH = 1_500;

    @Schema(title = Data.From.TITLE, description = Data.From.DESCRIPTION)
    @NotNull
    @PluginProperty(group = "source", internalStorageURI = true)
    private Object from;

    @Schema(
        title = "Key fields",
        description = """
            Creatio columns, after `mapping`, that identify a record, for example `Email` or an external ID column. Rows are matched on all of them together."""
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<List<String>> keyFields;

    @Schema(
        title = "Column mapping",
        description = """
            Renames source columns to Creatio columns, as `source: creatio`. Columns that are not listed are sent unchanged, and a mapped column missing from a row is skipped, not set to null."""
    )
    @PluginProperty(group = "processing")
    private Property<Map<String, String>> mapping;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rEntity = renderEntity(runContext);
        var rChunkSize = renderChunkSize(runContext);
        var rErrorMode = renderErrorMode(runContext);
        var rKeyFields = runContext.render(keyFields).asList(String.class);
        if (rKeyFields.isEmpty()) {
            throw new IllegalArgumentException("`keyFields` needs at least one column");
        }
        var rMapping = runContext.render(mapping).asMap(String.class, String.class);

        try (var connection = CreatioConnection.open(runContext, this)) {
            var session = new WriteSession(runContext, connection, rErrorMode);
            var rCollection = connection.collection(rEntity);
            forEachChunk(Data.from(from).read(runContext), rChunkSize, chunk -> {
                upsertChunk(connection, session, rCollection, rKeyFields, rMapping, chunk);
                session.endChunk();
            });
            return Output.builder()
                .created(session.created())
                .updated(session.updated())
                .failed(session.failed())
                .failedRows(session.finish())
                .build();
        }
    }

    private record Candidate(Map<String, Object> source, Map<String, Object> mapped, String signature, String condition) {
    }

    private void upsertChunk(CreatioConnection connection, WriteSession session, String entity, List<String> keys,
                             Map<String, String> columns, List<Map<String, Object>> chunk) throws Exception {
        var types = connection.fieldTypes(entity);
        var candidates = new ArrayList<Candidate>();
        var seen = new HashSet<String>();
        for (var source : chunk) {
            var mapped = applyMapping(source, columns);
            var missing = keys.stream().filter(key -> isBlank(mapped.get(key))).toList();
            if (!missing.isEmpty()) {
                session.rowError(source, "Missing or null key field(s): " + String.join(", ", missing));
                continue;
            }
            var signature = ODataFilter.signature(keys, mapped);
            if (!seen.add(signature)) {
                session.rowError(source, "Duplicate key in the same chunk: only the first row with this key is written");
                continue;
            }
            try {
                candidates.add(new Candidate(source, mapped, signature, ODataFilter.keyCondition(connection.dialect(), keys, mapped, types)));
            } catch (IllegalArgumentException e) {
                session.rowError(source, e.getMessage());
            }
        }

        Map<String, List<String>> existing;
        try {
            existing = lookup(connection, entity, keys, candidates);
        } catch (CreatioException e) {
            session.failChunk(candidates.stream().map(Candidate::source).toList(), e);
            return;
        }
        var ops = new ArrayList<WriteSession.Op>();
        for (var candidate : candidates) {
            var matches = existing.getOrDefault(candidate.signature(), List.of());
            if (matches.size() > 1) {
                session.rowError(candidate.source(), matches.size() + " records match keyFields " + keys + "; make the key unique");
            } else if (matches.size() == 1) {
                var body = new LinkedHashMap<>(candidate.mapped());
                body.remove("Id");
                ops.add(new WriteSession.Op(WriteSession.Kind.UPDATE, candidate.source(),
                    new BatchRequestBuilder.SubRequest("PATCH", connection.dialect().recordPath(entity, matches.getFirst()), body)));
            } else {
                ops.add(new WriteSession.Op(WriteSession.Kind.CREATE, candidate.source(),
                    new BatchRequestBuilder.SubRequest("POST", entity, candidate.mapped())));
            }
        }
        session.execute(ops);
    }

    private Map<String, List<String>> lookup(CreatioConnection connection, String entity, List<String> keys, List<Candidate> candidates) throws Exception {
        var found = new HashMap<String, List<String>>();
        var select = new ArrayList<String>(List.of("Id"));
        select.addAll(keys);

        var filter = new StringBuilder();
        for (var candidate : candidates) {
            var condition = candidate.condition();
            if (!filter.isEmpty() && ODataFilter.encodedLength(filter + " or " + condition) > MAX_LOOKUP_ENCODED_LENGTH) {
                query(connection, entity, filter.toString(), select, keys, found);
                filter.setLength(0);
            }
            filter.append(filter.isEmpty() ? "" : " or ").append(condition);
        }
        if (!filter.isEmpty()) {
            query(connection, entity, filter.toString(), select, keys, found);
        }
        return found;
    }

    private void query(CreatioConnection connection, String entity, String filter, List<String> select, List<String> keys,
                       Map<String, List<String>> found) throws Exception {
        var spec = new ODataPager.QuerySpec(filter, select, null, null, null, ODataPager.DEFAULT_PAGE_SIZE);
        ODataPager.read(connection, entity, spec, rows -> {
            for (var row : rows) {
                found.computeIfAbsent(ODataFilter.signature(keys, row), signature -> new ArrayList<>()).add(String.valueOf(row.get("Id")));
            }
        });
    }

    private static Map<String, Object> applyMapping(Map<String, Object> source, Map<String, String> columns) {
        var mapped = new LinkedHashMap<String, Object>();
        source.forEach((name, value) -> mapped.put(columns.getOrDefault(name, name), value));
        return mapped;
    }

    private static boolean isBlank(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Created records", description = """
            Number of records created.""")
        private final Integer created;

        @Schema(title = "Updated records", description = """
            Number of existing records updated.""")
        private final Integer updated;

        @Schema(title = "Failed rows", description = """
            Number of rows that were not written.""")
        private final Integer failed;

        @Schema(title = "Failed rows file", description = """
            URI of an ION file in internal storage with each failed source row, its HTTP status and its error message. Absent when no row failed.""")
        private final URI failedRows;
    }
}
