package io.kestra.plugin.creatio;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

/**
 * Runs against a real Creatio instance, skipped unless CREATIO_BASE_URL is set. It also checks the points the
 * Creatio documentation leaves open: $skip/$top paging, GUID and date-time literals in $filter, and the shape of
 * a failed $batch sub-response. Set CREATIO_IDENTITY_URL, CREATIO_CLIENT_ID and CREATIO_CLIENT_SECRET for OAuth,
 * or CREATIO_USERNAME and CREATIO_PASSWORD for forms authentication; CREATIO_ODATA_PATH is optional.
 */
@KestraTest
@EnabledIfEnvironmentVariable(named = "CREATIO_BASE_URL", matches = ".+")
class CreatioIT {
    @Inject
    private RunContextFactory runContextFactory;

    private static Property<String> env(String name) {
        var value = System.getenv(name);
        return value == null ? null : Property.ofValue(value);
    }

    private Query.QueryBuilder<?, ?> query() {
        var odata = env("CREATIO_ODATA_PATH");
        var builder = Query.builder().id(IdUtils.create()).type(Query.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).identityServiceUrl(env("CREATIO_IDENTITY_URL"))
            .clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact"));
        return odata == null ? builder : builder.odataPath(odata);
    }

    @Test
    void shouldPageWithSkipAndTop() throws Exception {
        var output = query().select(Property.ofValue(List.of("Id", "Name"))).pageSize(Property.ofValue(2)).top(Property.ofValue(5)).build().run(runContextFactory.of());

        assertThat(output.getSize(), lessThanOrEqualTo(5L));
        assertThat(output.getRows().stream().map(row -> row.get("Id")).distinct().count(), is(output.getSize()));
    }

    @Test
    void shouldFilterOnDateTimeLiteral() throws Exception {
        var output = query().filter(Property.ofValue("ModifiedOn ge 2000-01-01T00:00:00Z")).top(Property.ofValue(1)).build().run(runContextFactory.of());

        assertThat(output.getSize(), lessThanOrEqualTo(1L));
    }

    @Test
    void shouldUpsertThenDeleteWithGuidLiteralLookup() throws Exception {
        var name = "kestra-it-" + IdUtils.create();
        var runContext = runContextFactory.of();
        var upsert = Upsert.builder().id(IdUtils.create()).type(Upsert.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).identityServiceUrl(env("CREATIO_IDENTITY_URL"))
            .clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact")).keyFields(Property.ofValue(List.of("Name")))
            .errorMode(Property.ofValue(ErrorMode.CONTINUE))
            .from(List.of(Map.of("Name", name))).build();

        var first = upsert.run(runContext);
        var second = upsert.run(runContext);

        assertThat(first.getCreated(), is(1));
        assertThat(second.getUpdated(), is(1));

        var ids = query().filter(Property.ofValue("Name eq '" + name + "'")).build().run(runContext).getRows().stream().map(row -> String.valueOf(row.get("Id"))).toList();
        var lookup = query().filter(Property.ofValue("Id eq " + ids.getFirst())).build().run(runContext);
        assertThat(lookup.getSize(), is(1L));

        var delete = Delete.builder().id(IdUtils.create()).type(Delete.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).identityServiceUrl(env("CREATIO_IDENTITY_URL"))
            .clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact")).ids(Property.ofValue(ids)).build();
        assertThat(delete.run(runContext).getDeleted(), is(ids.size()));
    }

    @Test
    void shouldReportFailedSubResponseShape() throws Exception {
        var create = Create.builder().id(IdUtils.create()).type(Create.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).identityServiceUrl(env("CREATIO_IDENTITY_URL"))
            .clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact")).errorMode(Property.ofValue(ErrorMode.CONTINUE))
            .from(List.of(Map.of("NoSuchColumnForKestraIT", "x"))).build();

        var output = create.run(runContextFactory.of());

        assertThat(output.getFailed(), is(1));
    }
}
