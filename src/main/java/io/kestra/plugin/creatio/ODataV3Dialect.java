package io.kestra.plugin.creatio;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.serializers.JacksonMapper;
import org.apache.commons.lang3.StringUtils;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

// Follows the standard WCF Data Services (OData 3) behavior: the Creatio docs only describe the URL, headers and key syntax.
final class ODataV3Dialect implements ODataDialect {
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();
    private static final String COLLECTION_SUFFIX = "Collection";
    private static final Pattern DATE_TIME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,12})?(Z|[+-]\\d{2}:\\d{2})?$");
    private static final Pattern OFFSET = Pattern.compile("(Z|[+-]\\d{2}:\\d{2})$");
    private static final Pattern LOCATION_KEY = Pattern.compile("guid(?:'|%27)([0-9a-fA-F-]{36})");
    private static final int MAX_ERROR_LENGTH = 500;

    @Override
    public String defaultPath() {
        return "/0/ServiceModel/EntityDataService.svc";
    }

    @Override
    public String collection(String entity) {
        return entity.endsWith(COLLECTION_SUFFIX) ? entity : entity + COLLECTION_SUFFIX;
    }

    @Override
    public String recordPath(String collection, String id) {
        return collection + "(guid'" + id + "')";
    }

    @Override
    public String acceptHeader() {
        return "application/atom+xml; type=entry";
    }

    @Override
    public String contentType() {
        return "application/json; odata=verbose";
    }

    @Override
    public String notFoundHint() {
        return "Check the entity name (`Collection` is appended to it) and `odataPath` (/0/ServiceModel/EntityDataService.svc by default)";
    }

    @Override
    public String errorMessage(String body) {
        if (StringUtils.isBlank(body)) {
            return "No error detail returned by Creatio";
        }
        var trimmed = body.trim();
        var message = trimmed.startsWith("<") ? xmlMessage(trimmed) : jsonMessage(trimmed);
        var text = message != null ? message : trimmed;
        return text.length() > MAX_ERROR_LENGTH ? text.substring(0, MAX_ERROR_LENGTH) + "..." : text;
    }

    private static String jsonMessage(String body) {
        try {
            var message = MAPPER.readTree(body).path("error").path("message");
            if (message.isTextual()) {
                return message.asText();
            }
            return message.path("value").isTextual() ? message.path("value").asText() : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static String xmlMessage(String body) {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            var reader = factory.createXMLStreamReader(new StringReader(body));
            try {
                while (reader.hasNext()) {
                    if (reader.next() == XMLStreamConstants.START_ELEMENT && reader.getLocalName().equals("message")) {
                        return reader.getElementText().trim();
                    }
                }
            } finally {
                reader.close();
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    @Override
    public Page parsePage(CreatioConnection.Response response) {
        if (StringUtils.isBlank(response.body())) {
            throw new CreatioException("Empty response from Creatio (HTTP " + response.status() + ")");
        }
        return AtomFeed.parse(response.body());
    }

    @Override
    public String literal(Object value, String edmType) {
        if (edmType == null) {
            return literal(value);
        }
        var text = value instanceof BigDecimal decimal ? decimal.toPlainString() : String.valueOf(value);
        return switch (edmType) {
            case "Edm.String" -> ODataFilter.quote(text);
            case "Edm.Guid" -> {
                require(ODataFilter.isGuid(text), text, edmType);
                yield "guid'" + text + "'";
            }
            case "Edm.Boolean" -> {
                require(text.equals("true") || text.equals("false"), text, edmType);
                yield text;
            }
            case "Edm.Byte", "Edm.SByte", "Edm.Int16", "Edm.Int32", "Edm.Double" -> number(text, edmType);
            case "Edm.Int64" -> number(text, edmType) + "L";
            case "Edm.Decimal" -> number(text, edmType) + "M";
            case "Edm.Single" -> number(text, edmType) + "f";
            case "Edm.DateTime" -> "datetime'" + utcDateTime(text, edmType) + "'";
            case "Edm.DateTimeOffset" -> {
                require(DATE_TIME.matcher(text).matches() && OFFSET.matcher(text).find(), text, edmType);
                yield "datetimeoffset'" + text + "'";
            }
            default -> literal(value);
        };
    }

    @Override
    public String literal(Object value) {
        if (value instanceof Boolean) {
            return value.toString();
        }
        if (value instanceof Long) {
            return value + "L";
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.toPlainString() + "M";
        }
        if (value instanceof Number) {
            return value.toString();
        }
        var text = String.valueOf(value);
        if (ODataFilter.isGuid(text)) {
            return "guid'" + text + "'";
        }
        if (DATE_TIME.matcher(text).matches()) {
            try {
                return "datetime'" + utcDateTime(text, "Edm.DateTime") + "'";
            } catch (IllegalArgumentException e) {
                return ODataFilter.quote(text);
            }
        }
        return ODataFilter.quote(text);
    }

    @Override
    public String dateTimeLiteral(String isoDateTime) {
        return "datetime'" + utcDateTime(isoDateTime, "Edm.DateTime") + "'";
    }

    private static void require(boolean valid, String text, String edmType) {
        if (!valid) {
            throw new IllegalArgumentException("Value '" + text + "' is not a valid " + edmType);
        }
    }

    private static String number(String text, String edmType) {
        try {
            return new BigDecimal(text).toPlainString();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Value '" + text + "' is not a valid " + edmType, e);
        }
    }

    // Edm.DateTime has no offset and Creatio stores UTC; its precision is 100 ns.
    private static String utcDateTime(String text, String edmType) {
        require(DATE_TIME.matcher(text).matches(), text, edmType);
        try {
            var utc = OFFSET.matcher(text).find()
                ? OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime()
                : LocalDateTime.parse(text);
            return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(utc.withNano(utc.getNano() / 100 * 100));
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Value '" + text + "' is not a valid " + edmType, e);
        }
    }

    @Override
    public List<BatchRequestBuilder.SubResult> write(CreatioConnection connection, List<BatchRequestBuilder.SubRequest> requests, boolean continueOnError) {
        connection.logger().debug("OData 3 sends one request per row: {} request(s) for this chunk", requests.size());
        var results = new ArrayList<BatchRequestBuilder.SubResult>(requests.size());
        var stopped = false;
        for (var request : requests) {
            if (stopped) {
                results.add(new BatchRequestBuilder.SubResult(0, null, "Not processed: an earlier row of the chunk failed"));
                continue;
            }
            var result = send(connection, request);
            results.add(result);
            stopped = !continueOnError && !result.ok();
        }
        return results;
    }

    private BatchRequestBuilder.SubResult send(CreatioConnection connection, BatchRequestBuilder.SubRequest request) {
        String body = null;
        if (request.body() != null) {
            try {
                body = MAPPER.writeValueAsString(request.body());
            } catch (JsonProcessingException e) {
                return new BatchRequestBuilder.SubResult(0, null, "The row cannot be serialized to JSON: " + e.getOriginalMessage());
            }
        }
        CreatioConnection.Response response;
        try {
            response = connection.request(request.method(), request.url(), body);
        } catch (CreatioException e) {
            if (e.fatal()) {
                throw e;
            }
            return new BatchRequestBuilder.SubResult(0, null, e.getMessage());
        }
        if (response.status() == 401) {
            connection.requireSuccess(response, "a write request");
        }
        if (!response.ok()) {
            return new BatchRequestBuilder.SubResult(response.status(), null, errorMessage(response.body()));
        }
        return new BatchRequestBuilder.SubResult(response.status(), request.method().equals("POST") ? createdRecord(response) : null, null);
    }

    private JsonNode createdRecord(CreatioConnection.Response response) {
        String id = null;
        if (StringUtils.isNotBlank(response.body())) {
            try {
                var rows = AtomFeed.parse(response.body()).rows();
                if (!rows.isEmpty() && rows.getFirst().get("Id") != null) {
                    id = String.valueOf(rows.getFirst().get("Id"));
                }
            } catch (CreatioException e) {
                // fall back to the Location header
            }
        }
        if (id == null && response.location() != null) {
            var matcher = LOCATION_KEY.matcher(response.location());
            if (matcher.find()) {
                id = matcher.group(1);
            }
        }
        return id == null ? null : MAPPER.createObjectNode().put("Id", id);
    }
}
