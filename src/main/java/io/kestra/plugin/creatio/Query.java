package io.kestra.plugin.creatio;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import java.net.URI;
import java.util.List;
import java.util.Map;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Query Creatio records",
    description = """
        Reads records from an OData collection. Pages are requested with `$top` and `$skip`, sorted by `orderBy` and then by `Id` so rows keep a stable position between pages. \
        Creatio returns at most 20,000 records per response. For large results, use `fetchType: STORE` rather than `FETCH`."""
)
@Plugin(
    examples = {
        @Example(
            title = "Query Creatio accounts and log the count",
            full = true,
            code = """
                id: creatio_query_accounts
                namespace: company.team

                tasks:
                  - id: list_accounts
                    type: io.kestra.plugin.creatio.Query
                    baseUrl: "{{ secret('CREATIO_URL') }}"
                    identityServiceUrl: "{{ secret('CREATIO_IDENTITY_URL') }}"
                    clientId: "{{ secret('CREATIO_CLIENT_ID') }}"
                    clientSecret: "{{ secret('CREATIO_CLIENT_SECRET') }}"
                    entity: Account
                    select:
                      - Id
                      - Name
                      - Web
                    filter: "contains(Name, 'Acme')"
                    fetchType: FETCH

                  - id: log_results
                    type: io.kestra.plugin.core.log.Log
                    message: "Found {{ outputs.list_accounts.size }} accounts"
                """
        ),
        @Example(
            title = "Query contacts from the OData 3 service",
            full = true,
            code = """
                id: creatio_query_contacts_odata3
                namespace: company.team

                tasks:
                  - id: list_contacts
                    type: io.kestra.plugin.creatio.Query
                    baseUrl: "{{ secret('CREATIO_URL') }}"
                    odataVersion: V3
                    username: "{{ secret('CREATIO_USERNAME') }}"
                    password: "{{ secret('CREATIO_PASSWORD') }}"
                    entity: Contact
                    select:
                      - Id
                      - Name
                    filter: "substringof('Smith', Name)"
                    fetchType: FETCH
                """
        )
    }
)
public class Query extends AbstractEntityTask implements RunnableTask<Query.Output> {
    @Schema(title = "Filter", description = """
        OData `$filter` expression, for example `contains(Name, 'Acme')`.""")
    @PluginProperty(group = "processing")
    private Property<String> filter;

    @Schema(title = "Select", description = """
        Columns to return. All columns are returned when empty.""")
    @PluginProperty(group = "processing")
    private Property<List<String>> select;

    @Schema(title = "Expand", description = """
        Related entities to expand with `$expand`.""")
    @PluginProperty(group = "processing")
    private Property<List<String>> expand;

    @Schema(title = "Order by", description = """
        OData `$orderby` expression, for example `Name asc`. `Id` is always added as last sort key.""")
    @PluginProperty(group = "processing")
    private Property<String> orderBy;

    @Schema(title = "Top", description = """
        Maximum number of records to return. All matching records are returned when empty.""")
    @PluginProperty(group = "processing")
    private Property<@Min(1) Integer> top;

    @Schema(title = "Page size", description = """
        Number of records requested per page, between 1 and 20,000. Defaults to 1,000.""")
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<@Min(1) @Max(ODataPager.MAX_PAGE_SIZE) Integer> pageSize = Property.ofValue(ODataPager.DEFAULT_PAGE_SIZE);

    @Schema(
        title = "Fetch type",
        description = """
            `FETCH` returns all rows in `rows`, `FETCH_ONE` returns the first row in `row`, `STORE` writes the rows to an ION file in internal storage (`uri`), `NONE` only counts them. Defaults to `FETCH`."""
    )
    @Builder.Default
    @PluginProperty(group = "destination")
    private Property<FetchType> fetchType = Property.ofValue(FetchType.FETCH);

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rEntity = renderEntity(runContext);
        var rFetchType = runContext.render(fetchType).as(FetchType.class).orElse(FetchType.FETCH);
        var rPageSize = runContext.render(pageSize).as(Integer.class).orElse(ODataPager.DEFAULT_PAGE_SIZE);
        if (rPageSize < 1 || rPageSize > ODataPager.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("`pageSize` must be between 1 and " + ODataPager.MAX_PAGE_SIZE + ", got " + rPageSize);
        }
        var rTop = rFetchType == FetchType.FETCH_ONE ? Integer.valueOf(1) : runContext.render(top).as(Integer.class).orElse(null);

        var spec = new ODataPager.QuerySpec(
            runContext.render(filter).as(String.class).orElse(null),
            runContext.render(select).asList(String.class),
            runContext.render(expand).asList(String.class),
            runContext.render(orderBy).as(String.class).orElse(null),
            rTop,
            rPageSize
        );

        var sink = new RowSink(runContext, rFetchType);
        try (var connection = CreatioConnection.open(runContext, this)) {
            ODataPager.read(connection, connection.collection(rEntity), spec, sink::accept);
        }
        runContext.logger().info("Fetched {} record(s) from {}", sink.size(), rEntity);

        return Output.builder()
            .rows(sink.rows())
            .row(sink.row())
            .uri(sink.uri())
            .size(sink.size())
            .build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Rows", description = """
            Returned records. Set with `FETCH` only.""")
        private final List<Map<String, Object>> rows;

        @Schema(title = "Row", description = """
            First returned record. Set with `FETCH_ONE` only, and absent when nothing matched.""")
        private final Map<String, Object> row;

        @Schema(title = "URI", description = """
            URI of the ION file in internal storage holding the records. Set with `STORE` only.""")
        private final URI uri;

        @Schema(title = "Size", description = """
            Number of records returned.""")
        private final Long size;
    }
}
