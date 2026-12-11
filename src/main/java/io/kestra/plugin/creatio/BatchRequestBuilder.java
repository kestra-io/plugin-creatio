package io.kestra.plugin.creatio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.serializers.JacksonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the JSON {@code $batch} payload and maps sub-responses back to their sub-request.
 */
final class BatchRequestBuilder {
    static final int MAX_SUB_REQUESTS = 100;
    static final String JSON_CONTENT_TYPE = "application/json; charset=utf-8; IEEE754Compatible=true";

    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();

    private BatchRequestBuilder() {
    }

    record SubRequest(String method, String url, Map<String, Object> body) {
    }

    /**
     * {@code status} is 0 when the sub-request was never run (the batch stopped after an earlier failure).
     */
    record SubResult(int status, JsonNode body, String error) {
        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    static String build(List<SubRequest> requests, boolean continueOnError) {
        if (requests.size() > MAX_SUB_REQUESTS) {
            throw new IllegalArgumentException("A $batch holds at most " + MAX_SUB_REQUESTS + " sub-requests, got " + requests.size());
        }
        var root = MAPPER.createObjectNode();
        var array = root.putArray("requests");
        for (var i = 0; i < requests.size(); i++) {
            var request = requests.get(i);
            var node = array.addObject();
            node.put("id", String.valueOf(i));
            node.put("method", request.method());
            node.put("url", request.url());
            var headers = new LinkedHashMap<String, String>();
            headers.put("Accept", "application/json");
            if (request.body() != null) {
                headers.put("Content-Type", JSON_CONTENT_TYPE);
                node.set("body", MAPPER.valueToTree(request.body()));
            }
            if (continueOnError) {
                headers.put("Prefer", "continue-on-error");
            }
            node.set("headers", MAPPER.valueToTree(headers));
        }
        return root.toString();
    }

    static List<SubResult> parse(JsonNode response, int expected) {
        var byId = new HashMap<String, JsonNode>();
        for (var item : response.path("responses")) {
            byId.put(item.path("id").asText(), item);
        }
        var results = new ArrayList<SubResult>(expected);
        for (var i = 0; i < expected; i++) {
            var item = byId.get(String.valueOf(i));
            if (item == null) {
                results.add(new SubResult(0, null, "Not processed: the batch stopped after an earlier sub-request failed"));
                continue;
            }
            var status = item.path("status").asInt(0);
            var body = item.get("body");
            var result = new SubResult(status, body, null);
            results.add(status >= 200 && status < 300 ? result : new SubResult(status, body, errorMessage(body)));
        }
        return results;
    }

    static String errorMessage(JsonNode body) {
        if (body == null || body.isNull() || body.isMissingNode()) {
            return "No error detail returned by Creatio";
        }
        var message = body.path("error").path("message");
        if (message.isTextual()) {
            return message.asText();
        }
        var text = body.toString();
        return text.length() > 500 ? text.substring(0, 500) + "..." : text;
    }
}
