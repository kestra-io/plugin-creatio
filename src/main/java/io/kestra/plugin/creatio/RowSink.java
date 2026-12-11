package io.kestra.plugin.creatio;

import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.FileSerde;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Collects query rows according to a {@link FetchType}.
 */
final class RowSink {
    private final RunContext runContext;
    private final FetchType fetchType;
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private Path file;
    private OutputStream out;
    private long size;

    RowSink(RunContext runContext, FetchType fetchType) {
        this.runContext = runContext;
        this.fetchType = fetchType;
    }

    void accept(List<Map<String, Object>> page) throws IOException {
        for (var row : page) {
            switch (fetchType) {
                case FETCH -> rows.add(row);
                case FETCH_ONE -> {
                    if (size == 0) {
                        rows.add(row);
                    }
                }
                case STORE -> write(row);
                case NONE -> {
                }
            }
            size++;
        }
    }

    private void write(Map<String, Object> row) throws IOException {
        if (out == null) {
            file = runContext.workingDir().createTempFile(".ion");
            out = new BufferedOutputStream(Files.newOutputStream(file), FileSerde.BUFFER_SIZE);
        }
        FileSerde.write(out, row);
    }

    long size() {
        return size;
    }

    List<Map<String, Object>> rows() {
        return fetchType == FetchType.FETCH ? rows : null;
    }

    Map<String, Object> row() {
        return fetchType == FetchType.FETCH_ONE && !rows.isEmpty() ? rows.getFirst() : null;
    }

    URI uri() throws IOException {
        if (fetchType != FetchType.STORE) {
            return null;
        }
        if (out == null) {
            file = runContext.workingDir().createTempFile(".ion");
        } else {
            out.close();
        }
        return runContext.storage().putFile(file.toFile());
    }
}
