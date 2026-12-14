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
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

// Confirms the OData 3 behaviors the Creatio docs do not describe. Same variables as CreatioIT, plus CREATIO_ODATA3=true (the instance must expose the OData 3 service); CREATIO_ODATA3_PATH is optional.
@KestraTest
@EnabledIfEnvironmentVariable(named = "CREATIO_BASE_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CREATIO_ODATA3", matches = "true")
class CreatioODataV3IT {
    @Inject
    private RunContextFactory runContextFactory;

    private static Property<String> env(String name) {
        var value = System.getenv(name);
        return value == null ? null : Property.ofValue(value);
    }

    private Query.QueryBuilder<?, ?> query() {
        return Query.builder().id(IdUtils.create()).type(Query.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).odataVersion(Property.ofValue(ODataVersion.V3)).odataPath(env("CREATIO_ODATA3_PATH"))
            .identityServiceUrl(env("CREATIO_IDENTITY_URL")).clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact"));
    }

    private Upsert.UpsertBuilder<?, ?> upsert() {
        return Upsert.builder().id(IdUtils.create()).type(Upsert.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).odataVersion(Property.ofValue(ODataVersion.V3)).odataPath(env("CREATIO_ODATA3_PATH"))
            .identityServiceUrl(env("CREATIO_IDENTITY_URL")).clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact")).errorMode(Property.ofValue(ErrorMode.CONTINUE));
    }

    private Delete.DeleteBuilder<?, ?> delete() {
        return Delete.builder().id(IdUtils.create()).type(Delete.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).odataVersion(Property.ofValue(ODataVersion.V3)).odataPath(env("CREATIO_ODATA3_PATH"))
            .identityServiceUrl(env("CREATIO_IDENTITY_URL")).clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact"));
    }

    @Test
    void shouldReadAtomRowsAndPageWithSkipAndTop() throws Exception {
        var output = query().select(Property.ofValue(List.of("Id", "Name"))).pageSize(Property.ofValue(2)).top(Property.ofValue(5)).build().run(runContextFactory.of());

        assertThat(output.getSize(), lessThanOrEqualTo(5L));
        assertThat(output.getSize(), greaterThan(0L));
        assertThat(output.getRows().stream().map(row -> row.get("Id")).distinct().count(), is(output.getSize()));
    }

    @Test
    void shouldFilterOnDateTimeLiteralAndReadDateTimeValues() throws Exception {
        var output = query().filter(Property.ofValue("ModifiedOn ge datetime'2000-01-01T00:00:00'")).top(Property.ofValue(1)).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
        assertThat(String.valueOf(output.getRows().getFirst().get("ModifiedOn")).endsWith("Z"), is(true));
    }

    @Test
    void shouldFilterOnGuidLiteral() throws Exception {
        var first = query().select(Property.ofValue(List.of("Id"))).top(Property.ofValue(1)).build().run(runContextFactory.of());
        var id = String.valueOf(first.getRows().getFirst().get("Id"));

        var output = query().filter(Property.ofValue("Id eq guid'" + id + "'")).build().run(runContextFactory.of());

        assertThat(output.getSize(), is(1L));
    }

    @Test
    void shouldUpsertThenDeleteOneRequestPerRow() throws Exception {
        var name = "kestra-it-v3-" + IdUtils.create();
        var runContext = runContextFactory.of();
        var upsert = upsert().keyFields(Property.ofValue(List.of("Name"))).from(List.of(Map.of("Name", name))).build();

        var first = upsert.run(runContext);
        var second = upsert.run(runContext);

        assertThat(first.getCreated(), is(1));
        assertThat(second.getUpdated(), is(1));

        var ids = query().filter(Property.ofValue("Name eq '" + name + "'")).build().run(runContext).getRows().stream().map(row -> String.valueOf(row.get("Id"))).toList();
        assertThat(delete().ids(Property.ofValue(ids)).build().run(runContext).getDeleted(), is(ids.size()));
    }

    @Test
    void shouldReturnTheIdOfACreatedRecord() throws Exception {
        var name = "kestra-it-v3-" + IdUtils.create();
        var runContext = runContextFactory.of();
        var output = Create.builder().id(IdUtils.create()).type(Create.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).odataVersion(Property.ofValue(ODataVersion.V3)).odataPath(env("CREATIO_ODATA3_PATH"))
            .identityServiceUrl(env("CREATIO_IDENTITY_URL")).clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact")).from(List.of(Map.of("Name", name))).build().run(runContext);

        assertThat(output.getIds().size(), is(1));
        assertThat(delete().ids(Property.ofValue(output.getIds())).build().run(runContext).getDeleted(), is(1));
    }

    @Test
    void shouldReportAFailedRowOfASingleWrite() throws Exception {
        var create = Create.builder().id(IdUtils.create()).type(Create.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).odataVersion(Property.ofValue(ODataVersion.V3)).odataPath(env("CREATIO_ODATA3_PATH"))
            .identityServiceUrl(env("CREATIO_IDENTITY_URL")).clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact")).errorMode(Property.ofValue(ErrorMode.CONTINUE))
            .from(List.of(Map.of("NoSuchColumnForKestraIT", "x"))).build();

        var output = create.run(runContextFactory.of());

        assertThat(output.getFailed(), is(1));
    }

    @Test
    void shouldPollChangesWithADateTimeWatermark() throws Exception {
        var trigger = Trigger.builder().id(IdUtils.create()).type(Trigger.class.getName())
            .baseUrl(env("CREATIO_BASE_URL")).odataVersion(Property.ofValue(ODataVersion.V3)).odataPath(env("CREATIO_ODATA3_PATH"))
            .identityServiceUrl(env("CREATIO_IDENTITY_URL")).clientId(env("CREATIO_CLIENT_ID")).clientSecret(env("CREATIO_CLIENT_SECRET"))
            .username(env("CREATIO_USERNAME")).password(env("CREATIO_PASSWORD"))
            .entity(Property.ofValue("Contact")).build();
        var ctx = TestSupport.triggerContext(runContextFactory, trigger);

        trigger.evaluate(ctx.getKey(), ctx.getValue());

        assertDoesNotThrow(() -> trigger.evaluate(ctx.getKey(), ctx.getValue()));
    }
}
