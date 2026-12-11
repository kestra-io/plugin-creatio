package io.kestra.plugin.creatio;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Builds OData {@code $filter} fragments and normalizes key values for matching.
 */
final class ODataFilter {
    private static final Pattern GUID = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern DATE_TIME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,12})?(Z|[+-]\\d{2}:\\d{2})$");

    private ODataFilter() {
    }

    static boolean isGuid(String value) {
        return value != null && GUID.matcher(value).matches();
    }

    /**
     * GUID and date-time literal syntax follows the OData 4 URL conventions; Creatio's docs give no example for it.
     */
    static String literal(Object value) {
        if (value instanceof Boolean || value instanceof Number) {
            return value instanceof BigDecimal decimal ? decimal.toPlainString() : value.toString();
        }
        var text = String.valueOf(value);
        if (GUID.matcher(text).matches() || DATE_TIME.matcher(text).matches()) {
            return text;
        }
        return "'" + text.replace("'", "''") + "'";
    }

    static String keyCondition(List<String> keyFields, Map<String, Object> row) {
        var parts = keyFields.stream().map(field -> field + " eq " + literal(row.get(field))).toList();
        return "(" + String.join(" and ", parts) + ")";
    }

    /**
     * Normalizes a value for comparing a source key with the one Creatio returns: numbers are compared by value
     * (IEEE754Compatible turns some of them into strings) and text is compared case-insensitively, as the lookup
     * {@code $filter} may be.
     */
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
