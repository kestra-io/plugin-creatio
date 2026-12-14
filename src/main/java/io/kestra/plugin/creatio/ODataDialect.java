package io.kestra.plugin.creatio;

import java.util.List;
import java.util.Map;

// Everything that differs between the Creatio OData 4 and OData 3 services; auth, retries and redaction stay in CreatioConnection.
interface ODataDialect {
    record Page(List<Map<String, Object>> rows, String nextLink) {
    }

    String defaultPath();

    String collection(String entity);

    String recordPath(String collection, String id);

    String acceptHeader();

    String contentType();

    String notFoundHint();

    String errorMessage(String body);

    Page parsePage(CreatioConnection.Response response);

    String literal(Object value, String edmType);

    String literal(Object value);

    // The value is an ISO-8601 date-time with an offset, as read from a record or stored as the trigger watermark.
    String dateTimeLiteral(String isoDateTime);

    List<BatchRequestBuilder.SubResult> write(CreatioConnection connection, List<BatchRequestBuilder.SubRequest> requests, boolean continueOnError);
}
