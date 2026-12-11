package io.kestra.plugin.creatio;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.flows.State;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Output;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractWriteTask extends AbstractEntityTask {
    @Schema(
        title = "Error mode",
        description = """
            `FAIL` stops at the first chunk that holds an error and fails the task; nothing from that chunk is guaranteed to be written. \
            `CONTINUE` processes every row and reports the failed ones in `failedRows`; if at least one row failed, the task ends in `WARNING` instead of `SUCCESS`. Defaults to `FAIL`."""
    )
    @Builder.Default
    @PluginProperty(group = "reliability")
    protected Property<ErrorMode> errorMode = Property.ofValue(ErrorMode.FAIL);

    @Schema(
        title = "Chunk size",
        description = """
            Number of rows sent in one `$batch` request. Between 1 and 100, which is the maximum number of sub-requests Creatio accepts in a batch. Defaults to 100. \
            With `odataVersion: V3` there is no `$batch`: every row is its own request, and the chunk only groups rows for the `Upsert` lookup and for `errorMode`."""
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    protected Property<@Min(1) @Max(100) Integer> chunkSize = Property.ofValue(BatchRequestBuilder.MAX_SUB_REQUESTS);

    public interface WriteOutput extends Output {
        Integer getFailed();

        @Override
        default Optional<State.Type> finalState() {
            var rFailed = getFailed();
            return rFailed != null && rFailed > 0 ? Optional.of(State.Type.WARNING) : Optional.empty();
        }
    }

    @FunctionalInterface
    protected interface ChunkHandler {
        void handle(List<Map<String, Object>> chunk) throws Exception;
    }

    protected int renderChunkSize(RunContext runContext) throws IllegalVariableEvaluationException {
        var rChunkSize = runContext.render(chunkSize).as(Integer.class).orElse(BatchRequestBuilder.MAX_SUB_REQUESTS);
        if (rChunkSize < 1 || rChunkSize > BatchRequestBuilder.MAX_SUB_REQUESTS) {
            throw new IllegalArgumentException("`chunkSize` must be between 1 and " + BatchRequestBuilder.MAX_SUB_REQUESTS + ", got " + rChunkSize);
        }
        return rChunkSize;
    }

    protected ErrorMode renderErrorMode(RunContext runContext) throws IllegalVariableEvaluationException {
        return runContext.render(errorMode).as(ErrorMode.class).orElse(ErrorMode.FAIL);
    }

    protected static void forEachChunk(Flux<Map<String, Object>> rows, int size, ChunkHandler handler) throws Exception {
        try {
            rows.buffer(size)
                .concatMap(chunk -> Mono.fromCallable(() -> {
                    handler.handle(chunk);
                    return chunk.size();
                }), 1)
                .blockLast();
        } catch (RuntimeException e) {
            var cause = Exceptions.unwrap(e);
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw e;
        }
    }
}
