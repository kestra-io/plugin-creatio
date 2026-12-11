package io.kestra.plugin.creatio;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Creatio returns at most 20,000 records per response; a next-page link (@odata.nextLink, or link rel="next" in OData 3) is followed only if Creatio sends one.
final class ODataPager {
    static final int MAX_PAGE_SIZE = 20_000;
    static final int DEFAULT_PAGE_SIZE = 1_000;

    private ODataPager() {
    }

    record QuerySpec(String filter, List<String> select, List<String> expand, String orderBy, Integer top, int pageSize) {
    }

    @FunctionalInterface
    interface PageConsumer {
        void accept(List<Map<String, Object>> rows) throws Exception;
    }

    static List<Map<String, Object>> page(CreatioConnection connection, String entity, QuerySpec spec, int top, int skip) {
        var response = connection.get(entity, params(spec, top, skip));
        connection.requireSuccess(response, "reading " + entity);
        return connection.dialect().parsePage(response).rows();
    }

    static long read(CreatioConnection connection, String entity, QuerySpec spec, PageConsumer consumer) throws Exception {
        var fetched = 0L;
        var skip = 0;
        String nextLink = null;
        while (true) {
            var pageTop = spec.top() == null ? spec.pageSize() : (int) Math.min(spec.pageSize(), spec.top() - fetched);
            var response = nextLink != null ? connection.getNextLink(nextLink) : connection.get(entity, params(spec, pageTop, skip));
            connection.requireSuccess(response, "reading " + entity);
            var page = connection.dialect().parsePage(response);

            var rows = new ArrayList<Map<String, Object>>();
            for (var item : page.rows()) {
                if (spec.top() != null && fetched + rows.size() >= spec.top()) {
                    break;
                }
                rows.add(item);
            }
            if (!rows.isEmpty()) {
                consumer.accept(rows);
            }
            fetched += rows.size();

            if (spec.top() != null && fetched >= spec.top()) {
                return fetched;
            }
            var link = page.nextLink();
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

    // Ending the sort with Id keeps rows at a stable position between pages.
    static String orderBy(String userOrderBy) {
        if (StringUtils.isBlank(userOrderBy)) {
            return "Id";
        }
        var last = StringUtils.substringAfterLast("," + userOrderBy.trim(), ",").trim().split("\\s+")[0];
        return last.equals("Id") ? userOrderBy.trim() : userOrderBy.trim() + ",Id";
    }
}
