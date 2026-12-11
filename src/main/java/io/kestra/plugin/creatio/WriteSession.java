package io.kestra.plugin.creatio;

import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.FileSerde;
import org.slf4j.Logger;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class WriteSession {
    static final int MAX_RETURNED_IDS = 1_000;

    enum Kind { CREATE, UPDATE, DELETE }

    record Op(Kind kind, Map<String, Object> row, BatchRequestBuilder.SubRequest request) {
    }

    private final RunContext runContext;
    private final CreatioConnection connection;
    private final boolean continueOnError;
    private final Logger logger;

    private int created;
    private int updated;
    private int deleted;
    private int failed;
    private int chunkFailed;
    private String firstError;
    private final List<String> ids = new ArrayList<>();

    private Path failedFile;
    private OutputStream failedOut;
    private boolean finished;
    private URI failedRowsUri;

    WriteSession(RunContext runContext, CreatioConnection connection, ErrorMode errorMode) {
        this.runContext = runContext;
        this.connection = connection;
        this.continueOnError = errorMode == ErrorMode.CONTINUE;
        this.logger = runContext.logger();
    }

    void rowError(Map<String, Object> row, String message) throws IOException {
        recordFailure(row, null, message);
    }

    void execute(List<Op> ops) throws IOException {
        if (ops.isEmpty() || (!continueOnError && chunkFailed > 0)) {
            return;
        }
        List<BatchRequestBuilder.SubResult> results;
        try {
            results = connection.write(ops.stream().map(Op::request).toList(), continueOnError);
        } catch (CreatioException e) {
            failChunk(ops.stream().map(Op::row).toList(), e);
            return;
        }
        for (var i = 0; i < ops.size(); i++) {
            var op = ops.get(i);
            var result = results.get(i);
            if (!result.ok()) {
                recordFailure(op.row(), result.status() == 0 ? null : result.status(), connection.redact(result.error()));
                continue;
            }
            switch (op.kind()) {
                case CREATE -> {
                    created++;
                    var id = result.body() == null ? null : result.body().path("Id").asText(null);
                    if (id != null && ids.size() < MAX_RETURNED_IDS) {
                        ids.add(id);
                    }
                }
                case UPDATE -> updated++;
                case DELETE -> deleted++;
            }
        }
    }

    // With CONTINUE a whole-request failure fails the rows it covered and the run moves to the next chunk.
    void failChunk(List<Map<String, Object>> rows, CreatioException error) throws IOException {
        if (!continueOnError || error.fatal()) {
            throw error;
        }
        for (var row : rows) {
            recordFailure(row, error.status(), error.getMessage());
        }
    }

    void endChunk() throws IOException {
        logger.info("Chunk done: created={}, updated={}, deleted={}, failed={}", created, updated, deleted, failed);
        var hadFailures = chunkFailed > 0;
        chunkFailed = 0;
        if (hadFailures && !continueOnError) {
            var uri = finish();
            throw new CreatioException("Failed on " + failed + " row(s), first error: " + firstError
                + (uri == null ? "" : ". Failed rows are stored at " + uri)
                + ". Set `errorMode: CONTINUE` to process the remaining rows anyway");
        }
    }

    private void recordFailure(Map<String, Object> row, Integer status, String message) throws IOException {
        failed++;
        chunkFailed++;
        if (firstError == null) {
            firstError = message;
        }
        if (failedOut == null) {
            failedFile = runContext.workingDir().createTempFile(".ion");
            failedOut = new BufferedOutputStream(Files.newOutputStream(failedFile), FileSerde.BUFFER_SIZE);
        }
        var entry = new LinkedHashMap<String, Object>();
        entry.put("row", row);
        entry.put("status", status);
        entry.put("error", message);
        FileSerde.write(failedOut, entry);
    }

    URI finish() throws IOException {
        if (!finished) {
            finished = true;
            if (failedOut != null) {
                failedOut.close();
                failedRowsUri = runContext.storage().putFile(failedFile.toFile());
            }
        }
        return failedRowsUri;
    }

    URI complete() throws IOException {
        var uri = finish();
        if (failed > 0) {
            logger.warn("{} row(s) failed and were skipped (errorMode: CONTINUE), first error: {}{}. The task ends in WARNING",
                failed, firstError, uri == null ? "" : ". Failed rows are stored at " + uri);
        }
        return uri;
    }

    int created() {
        return created;
    }

    int updated() {
        return updated;
    }

    int deleted() {
        return deleted;
    }

    int failed() {
        return failed;
    }

    List<String> ids() {
        return ids;
    }
}
