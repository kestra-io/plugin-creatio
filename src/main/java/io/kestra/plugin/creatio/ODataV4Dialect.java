package io.kestra.plugin.creatio;

import com.fasterxml.jackson.core.type.TypeReference;
import io.kestra.core.serializers.JacksonMapper;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class ODataV4Dialect implements ODataDialect {
    private static final TypeReference<Map<String, Object>> ROW = new TypeReference<>() {
    };

    @Override
    public String defaultPath() {
        return "/0/odata";
    }

    @Override
    public String collection(String entity) {
        return entity;
    }

    @Override
    public String recordPath(String collection, String id) {
        return collection + "(" + id + ")";
    }

    @Override
    public String acceptHeader() {
        return "application/json";
    }

    @Override
    public String contentType() {
        return BatchRequestBuilder.JSON_CONTENT_TYPE;
    }

    @Override
    public String notFoundHint() {
        return "Check the entity (collection) name and `odataPath` (/0/odata on .NET Framework instances, /odata on .NET)";
    }

    @Override
    public String errorMessage(String body) {
        return BatchRequestBuilder.errorMessage(CreatioConnection.safeJson(body));
    }

    @Override
    public Page parsePage(CreatioConnection.Response response) {
        var root = response.json();
        var rows = new ArrayList<Map<String, Object>>();
        for (var item : root.path("value")) {
            rows.add(JacksonMapper.ofJson().convertValue(item, ROW));
        }
        var link = root.path("@odata.nextLink").asText(null);
        return new Page(rows, StringUtils.isBlank(link) ? null : link);
    }

    @Override
    public String literal(Object value, String edmType) {
        return ODataFilter.literal(value, edmType);
    }

    @Override
    public String literal(Object value) {
        return ODataFilter.literal(value);
    }

    @Override
    public String dateTimeLiteral(String isoDateTime) {
        return isoDateTime;
    }

    @Override
    public List<BatchRequestBuilder.SubResult> write(CreatioConnection connection, List<BatchRequestBuilder.SubRequest> requests, boolean continueOnError) {
        return connection.batch(requests, continueOnError);
    }
}
