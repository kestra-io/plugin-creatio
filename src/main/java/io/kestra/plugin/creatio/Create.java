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
import java.util.List;
import java.util.Map;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Create Creatio records",
    description = """
        Creates one record per input row with `POST` sub-requests grouped in `$batch` requests of at most 100. \
        With `odataVersion: V3` each row is its own `POST` request instead. Use `Upsert` instead to avoid duplicates when records may already exist."""
)
@Plugin(
    examples = {
        @Example(
            title = "Create two contacts",
            full = true,
            code = """
                id: creatio_create_contacts
                namespace: company.team

                tasks:
                  - id: create_contacts
                    type: io.kestra.plugin.creatio.Create
                    baseUrl: "{{ secret('CREATIO_URL') }}"
                    identityServiceUrl: "{{ secret('CREATIO_IDENTITY_URL') }}"
                    clientId: "{{ secret('CREATIO_CLIENT_ID') }}"
                    clientSecret: "{{ secret('CREATIO_CLIENT_SECRET') }}"
                    entity: Contact
                    from:
                      - Name: Ada Lovelace
                        Email: ada@example.com
                      - Name: Alan Turing
                        Email: alan@example.com
                    errorMode: CONTINUE
                """
        )
    }
)
public class Create extends AbstractWriteTask implements RunnableTask<Create.Output>, Data.From {
    @Schema(title = Data.From.TITLE, description = Data.From.DESCRIPTION + """
         Each row becomes the body of one record to create.""")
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
                var ops = chunk.stream()
                    .map(row -> new WriteSession.Op(WriteSession.Kind.CREATE, row, new BatchRequestBuilder.SubRequest("POST", rCollection, row)))
                    .toList();
                session.execute(ops);
                session.endChunk();
            });
            return Output.builder()
                .created(session.created())
                .failed(session.failed())
                .failedRows(session.finish())
                .ids(session.ids())
                .build();
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Created records", description = """
            Number of records created.""")
        private final Integer created;

        @Schema(title = "Failed rows", description = """
            Number of rows that could not be created.""")
        private final Integer failed;

        @Schema(title = "Failed rows file", description = """
            URI of an ION file in internal storage with each failed row, its HTTP status and its error message. Absent when no row failed.""")
        private final URI failedRows;

        @Schema(title = "Created IDs", description = """
            `Id` of the created records, limited to the first 1,000.""")
        private final List<String> ids;
    }
}
