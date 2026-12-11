package io.kestra.plugin.creatio;

import com.fasterxml.jackson.core.type.TypeReference;
import io.kestra.core.serializers.JacksonMapper;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Client-driven {@code $top}/{@code $skip} paging. Creatio returns at most 20,000 records per response; if it
 * does send an {@code @odata.nextLink}, that link is followed instead.
 */
final class ODataPager {
    static final int MAX_PAGE_SIZE = 20_000;
    static final int DEFAULT_PAGE_SIZE = 1_000;

    private static final TypeReference<Map<String, Object>> ROW = new TypeReference<>() {
    };

    private ODataPager() {
    }

    record QuerySpec(String filter, List<String> select, List<String> expand, String orderBy, Integer top, int pageSize) {
    }

    @FunctionalInterface
    interface PageConsumer {
        void accept(List<Map<String, Object>> rows) throws Exception;
    }

    static long read(CreatioConnection connection, String entity, QuerySpec spec, PageConsumer consumer) throws Exception {
        var fetched = 0L;
        var skip = 0;
        String nextLink = null;
        while (true) {
            var pageTop = spec.top() == null ? spec.pageSize() : (int) Math.min(spec.pageSize(), spec.top() - fetched);
            var response = nextLink != null ? connection.getNextLink(nextLink) : connection.get(entity, params(spec, pageTop, skip));
            connection.requireSuccess(response, "reading " + entity);
            var root = response.json();

            var rows = new ArrayList<Map<String, Object>>();
            for (var item : root.path("value")) {
                if (spec.top() != null && fetched + rows.size() >= spec.top()) {
                    break;
                }
                rows.add(JacksonMapper.ofJson().convertValue(item, ROW));
            }
            if (!rows.isEmpty()) {
                consumer.accept(rows);
            }
            fetched += rows.size();

            if (spec.top() != null && fetched >= spec.top()) {
                return fetched;
            }
            var link = root.path("@odata.nextLink").asText(null);
            if (StringUtils.isNotBlank(link)) {
                nextLink = link;
                continue;
            }
            if (rows.size() < pageTop) {
                return fetched;
            }
            nextLink = null;
            skip += rows.size();
        }
    }

    private static Map<String, String> params(QuerySpec spec, int pageTop, int skip) {
        var params = new LinkedHashMap<String, String>();
        if (StringUtils.isNotBlank(spec.filter())) {
            params.put("$filter", spec.filter());
        }
        if (spec.select() != null && !spec.select().isEmpty()) {
            params.put("$select", String.join(",", spec.select()));
        }
        if (spec.expand() != null && !spec.expand().isEmpty()) {
            params.put("$expand", String.join(",", spec.expand()));
        }
        params.put("$orderby", orderBy(spec.orderBy()));
        params.put("$top", String.valueOf(pageTop));
        if (skip > 0) {
            params.put("$skip", String.valueOf(skip));
        }
        return params;
    }

    /**
     * Ends the sort with {@code Id} so that rows keep a stable position between pages.
     */
    static String orderBy(String userOrderBy) {
        if (StringUtils.isBlank(userOrderBy)) {
            return "Id";
        }
        var last = StringUtils.substringAfterLast("," + userOrderBy.trim(), ",").trim().split("\\s+")[0];
        return last.equals("Id") ? userOrderBy.trim() : userOrderBy.trim() + ",Id";
    }
}
