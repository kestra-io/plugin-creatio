package io.kestra.plugin.creatio;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Data;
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
import java.util.LinkedHashMap;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Update Creatio records",
    description = """
        Updates records by `Id` with `PATCH` sub-requests grouped in `$batch` requests of at most 100, or one `PATCH` request per row with `odataVersion: V3`. \
        Each input row must carry the `Id` of the record; the other columns are the fields to change. A row without a valid `Id` is reported as failed."""
)
@Plugin(
    examples = {
        @Example(
            title = "Update the phone number of a contact",
            full = true,
            code = """
                id: creatio_update_contact
                namespace: company.team

                tasks:
                  - id: update_contact
                    type: io.kestra.plugin.creatio.Update
                    baseUrl: "{{ secret('CREATIO_URL') }}"
                    identityServiceUrl: "{{ secret('CREATIO_IDENTITY_URL') }}"
                    clientId: "{{ secret('CREATIO_CLIENT_ID') }}"
                    clientSecret: "{{ secret('CREATIO_CLIENT_SECRET') }}"
                    entity: Contact
                    from:
                      - Id: 4c63c8fa-3ef2-4c1d-8a3b-0a0b9a6a1a11
                        MobilePhone: "+33102030405"
                """
        )
    }
)
public class Update extends AbstractWriteTask implements RunnableTask<Update.Output>, Data.From {
    @Schema(title = Data.From.TITLE, description = Data.From.DESCRIPTION + """
         Each row must contain the `Id` of the record to update.""")
    @NotNull
    @PluginProperty(group = "source", internalStorageURI = true)
    private Object from;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rEntity = renderEntity(runContext);
        var rChunkSize = renderChunkSize(runContext);
        var rErrorMode = renderErrorMode(runContext);

        try (var connection = CreatioConnection.open(runContext, this)) {
            var session = new WriteSession(runContext, connection, rErrorMode);
            var rCollection = connection.collection(rEntity);
            forEachChunk(Data.from(from).read(runContext), rChunkSize, chunk -> {
                var ops = new ArrayList<WriteSession.Op>();
                for (var row : chunk) {
                    var id = row.get("Id");
                    if (id == null || !ODataFilter.isGuid(String.valueOf(id))) {
                        session.rowError(row, "Row has no valid `Id` (GUID) to update");
                        continue;
                    }
                    var body = new LinkedHashMap<>(row);
                    body.remove("Id");
                    ops.add(new WriteSession.Op(WriteSession.Kind.UPDATE, row, new BatchRequestBuilder.SubRequest("PATCH", connection.dialect().recordPath(rCollection, String.valueOf(id)), body)));
                }
                session.execute(ops);
                session.endChunk();
            });
            return Output.builder()
                .updated(session.updated())
                .failed(session.failed())
                .failedRows(session.finish())
                .build();
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Updated records", description = """
            Number of records updated.""")
        private final Integer updated;

        @Schema(title = "Failed rows", description = """
            Number of rows that could not be updated.""")
        private final Integer failed;

        @Schema(title = "Failed rows file", description = """
            URI of an ION file in internal storage with each failed row, its HTTP status and its error message. Absent when no row failed.""")
        private final URI failedRows;
    }
}
