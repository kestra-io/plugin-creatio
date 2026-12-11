package io.kestra.plugin.creatio;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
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
import java.util.LinkedHashMap;
import java.util.List;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Delete Creatio records",
    description = """
        Deletes records by `Id` with `DELETE` sub-requests grouped in `$batch` requests of at most 100, or one `DELETE` request per record with `odataVersion: V3`."""
)
@Plugin(
    examples = {
        @Example(
            title = "Delete a contact by Id",
            full = true,
            code = """
                id: creatio_delete_contact
                namespace: company.team

                tasks:
                  - id: delete_contact
                    type: io.kestra.plugin.creatio.Delete
                    baseUrl: "{{ secret('CREATIO_URL') }}"
                    identityServiceUrl: "{{ secret('CREATIO_IDENTITY_URL') }}"
                    clientId: "{{ secret('CREATIO_CLIENT_ID') }}"
                    clientSecret: "{{ secret('CREATIO_CLIENT_SECRET') }}"
                    entity: Contact
                    ids:
                      - 4c63c8fa-3ef2-4c1d-8a3b-0a0b9a6a1a11
                """
        )
    }
)
public class Delete extends AbstractWriteTask implements RunnableTask<Delete.Output> {
    @Schema(title = "Record IDs", description = """
        `Id` (GUID) of the records to delete.""")
    @NotNull
    @PluginProperty(group = "main")
    private Property<List<String>> ids;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rEntity = renderEntity(runContext);
        var rChunkSize = renderChunkSize(runContext);
        var rErrorMode = renderErrorMode(runContext);
        var rIds = runContext.render(ids).asList(String.class);

        try (var connection = CreatioConnection.open(runContext, this)) {
            var session = new WriteSession(runContext, connection, rErrorMode);
            var rCollection = connection.collection(rEntity);
            for (var start = 0; start < rIds.size(); start += rChunkSize) {
                var ops = new ArrayList<WriteSession.Op>();
                for (var id : rIds.subList(start, Math.min(start + rChunkSize, rIds.size()))) {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("Id", id);
                    if (!ODataFilter.isGuid(id)) {
                        session.rowError(row, "`" + id + "` is not a valid Id (GUID)");
                        continue;
                    }
                    ops.add(new WriteSession.Op(WriteSession.Kind.DELETE, row, new BatchRequestBuilder.SubRequest("DELETE", connection.dialect().recordPath(rCollection, id), null)));
                }
                session.execute(ops);
                session.endChunk();
            }
            return Output.builder()
                .deleted(session.deleted())
                .failed(session.failed())
                .failedRows(session.finish())
                .build();
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Deleted records", description = """
            Number of records deleted.""")
        private final Integer deleted;

        @Schema(title = "Failed rows", description = """
            Number of records that could not be deleted.""")
        private final Integer failed;

        @Schema(title = "Failed rows file", description = """
            URI of an ION file in internal storage with each failed record, its HTTP status and its error message. Absent when nothing failed.""")
        private final URI failedRows;
    }
}
