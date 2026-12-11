package io.kestra.plugin.creatio;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class ODataFilter {
    private static final Pattern GUID = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern DATE_TIME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,12})?(Z|[+-]\\d{2}:\\d{2})$");

    private ODataFilter() {
    }

    static boolean isGuid(String value) {
        return value != null && GUID.matcher(value).matches();
    }

    private static final Pattern DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Set<String> NUMERIC = Set.of("Edm.Byte", "Edm.SByte", "Edm.Int16", "Edm.Int32", "Edm.Int64", "Edm.Decimal", "Edm.Double", "Edm.Single");

    // The syntax follows the OData 4 URL conventions; Creatio's docs give no GUID or date-time example.
    static String literal(Object value, String edmType) {
        if (edmType == null) {
            return literal(value);
        }
        var text = value instanceof BigDecimal decimal ? decimal.toPlainString() : String.valueOf(value);
        if (edmType.equals("Edm.String")) {
            return quote(text);
        }
        if (NUMERIC.contains(edmType)) {
            if (!isNumber(text)) {
                throw new IllegalArgumentException("Value '" + text + "' is not a valid " + edmType);
            }
            return new BigDecimal(text).toPlainString();
        }
        var valid = switch (edmType) {
            case "Edm.Guid" -> GUID.matcher(text).matches();
            case "Edm.DateTimeOffset" -> DATE_TIME.matcher(text).matches();
            case "Edm.Date" -> DATE.matcher(text).matches();
            case "Edm.Boolean" -> text.equals("true") || text.equals("false");
            default -> true;
        };
        if (!valid) {
            throw new IllegalArgumentException("Value '" + text + "' is not a valid " + edmType);
        }
        return switch (edmType) {
            case "Edm.Guid", "Edm.DateTimeOffset", "Edm.Date", "Edm.Boolean" -> text;
            default -> literal(value);
        };
    }

    private static boolean isNumber(String text) {
        try {
            new BigDecimal(text);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static String quote(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    // Used only when the column type is unknown: guesses it from the value.
    static String literal(Object value) {
        if (value instanceof Boolean || value instanceof Number) {
            return value instanceof BigDecimal decimal ? decimal.toPlainString() : value.toString();
        }
        var text = String.valueOf(value);
        if (GUID.matcher(text).matches() || DATE_TIME.matcher(text).matches()) {
            return text;
        }
        return quote(text);
    }

    static String keyCondition(ODataDialect dialect, List<String> keyFields, Map<String, Object> row, Map<String, String> types) {
        var parts = new ArrayList<String>();
        for (var field : keyFields) {
            try {
                parts.add(field + " eq " + dialect.literal(row.get(field), types.get(field)));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Key field " + field + ": " + e.getMessage(), e);
            }
        }
        return "(" + String.join(" and ", parts) + ")";
    }

    static int encodedLength(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").length();
    }

    // IEEE754Compatible turns some numbers into strings, and the lookup $filter may be case-insensitive.
    static String normalize(Object value) {
        if (value == null) {
            return "";
        }
        var text = String.valueOf(value).trim();
        try {
            return new BigDecimal(text).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return text.toLowerCase(Locale.ROOT);
        }
    }

    static String signature(List<String> keyFields, Map<String, Object> row) {
        return String.join("\u001f", keyFields.stream().map(field -> normalize(row.get(field))).toList());
    }
}
