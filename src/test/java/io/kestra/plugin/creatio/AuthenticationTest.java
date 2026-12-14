package io.kestra.plugin.creatio;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class AuthenticationTest {
    @Inject
    private RunContextFactory runContextFactory;

    private Query.QueryBuilder<?, ?> base(WireMockRuntimeInfo info) {
        return Query.builder()
            .id(IdUtils.create())
            .type(Query.class.getName())
            .baseUrl(Property.ofValue(TestSupport.url(info)))
            .entity(Property.ofValue("Contact"));
    }

    private void stubQuery() {
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(okJson("{\"value\":[{\"Id\":\"1\"}]}")));
    }

    @Test
    void shouldRequestTokenWithClientCredentials(WireMockRuntimeInfo info) throws Exception {
        TestSupport.stubToken();
        stubQuery();

        base(info).identityServiceUrl(Property.ofValue(TestSupport.url(info) + "/"))
            .clientId(Property.ofValue("my-client")).clientSecret(Property.ofValue("my-secret")).build().run(runContextFactory.of());

        verify(postRequestedFor(urlPathEqualTo("/connect/token"))
            .withHeader("Content-Type", containing("application/x-www-form-urlencoded"))
            .withRequestBody(containing("grant_type=client_credentials"))
            .withRequestBody(containing("client_id=my-client"))
            .withRequestBody(containing("client_secret=my-secret")));
    }

    @Test
    void shouldFailWithoutLeakingSecretWhenTokenEndpointRejects(WireMockRuntimeInfo info) {
        stubFor(post(urlPathEqualTo("/connect/token")).willReturn(aResponse().withStatus(401).withHeader("Content-Type", "application/json").withBody("{\"error\":\"invalid_client\"}")));

        var error = assertThrows(CreatioException.class, () -> base(info).identityServiceUrl(Property.ofValue(TestSupport.url(info)))
            .clientId(Property.ofValue("my-client")).clientSecret(Property.ofValue("my-secret")).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("invalid_client"));
        assertThat(error.getMessage(), containsString("HTTP 401"));
        assertThat(error.getMessage(), not(containsString("my-secret")));
    }

    @Test
    void shouldLoginWithFormsUsingCrtCsrf(WireMockRuntimeInfo info) throws Exception {
        assertFormsLogin("CRT_CSRF", info);
    }

    @Test
    void shouldLoginWithFormsUsingLegacyBpmCsrf(WireMockRuntimeInfo info) throws Exception {
        assertFormsLogin("BPMCSRF", info);
    }

    private void assertFormsLogin(String csrfCookie, WireMockRuntimeInfo info) throws Exception {
        stubFor(post(urlPathEqualTo("/ServiceModel/AuthService.svc/Login")).willReturn(okJson("{\"Code\":0,\"Message\":\"\"}")
            .withHeader("Set-Cookie", ".ASPXAUTH=auth-cookie; path=/; HttpOnly", csrfCookie + "=csrf-value; path=/")));
        stubQuery();

        base(info).username(Property.ofValue("Supervisor")).password(Property.ofValue("pwd")).build().run(runContextFactory.of());

        verify(postRequestedFor(urlPathEqualTo("/ServiceModel/AuthService.svc/Login"))
            .withHeader("ForceUseSession", equalTo("true"))
            .withRequestBody(containing("\"UserName\":\"Supervisor\"")));
        verify(getRequestedFor(urlPathEqualTo("/0/odata/Contact"))
            .withHeader(csrfCookie, equalTo("csrf-value"))
            .withHeader("ForceUseSession", equalTo("true"))
            .withHeader("Cookie", containing(".ASPXAUTH=auth-cookie")));
    }

    @Test
    void shouldReportFormsLoginFailure(WireMockRuntimeInfo info) {
        stubFor(post(urlPathEqualTo("/ServiceModel/AuthService.svc/Login")).willReturn(okJson("{\"Code\":1,\"Message\":\"Wrong login or password\"}")));

        var error = assertThrows(CreatioException.class, () -> base(info).username(Property.ofValue("u")).password(Property.ofValue("pass-1234")).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("Wrong login or password"));
    }

    @Test
    void shouldMentionCsrfHeaderOnForbiddenWithFormsAuth(WireMockRuntimeInfo info) {
        stubFor(post(urlPathEqualTo("/ServiceModel/AuthService.svc/Login")).willReturn(okJson("{\"Code\":0}")
            .withHeader("Set-Cookie", ".ASPXAUTH=a; path=/", "CRT_CSRF=c; path=/")));
        stubFor(get(urlPathEqualTo("/0/odata/Contact")).willReturn(aResponse().withStatus(403)));

        var error = assertThrows(CreatioException.class, () -> base(info).username(Property.ofValue("u")).password(Property.ofValue("pass-1234")).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("CSRF"));
        assertThat(error.getMessage(), containsString("CRT_CSRF"));
    }

    @Test
    void shouldFailFastWithoutCredentials(WireMockRuntimeInfo info) {
        var error = assertThrows(IllegalArgumentException.class, () -> base(info).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("clientId"));
        assertThat(error.getMessage(), containsString("username"));
    }

    @Test
    void shouldRequireIdentityServiceUrlWithClientId(WireMockRuntimeInfo info) {
        var error = assertThrows(IllegalArgumentException.class, () -> base(info).clientId(Property.ofValue("c")).clientSecret(Property.ofValue("client-secret-value")).build().run(runContextFactory.of()));

        assertThat(error.getMessage(), containsString("identityServiceUrl"));
    }

    @Test
    void shouldNotExposeSecretsInToString(WireMockRuntimeInfo info) {
        var task = base(info).clientSecret(Property.ofValue("super-secret")).password(Property.ofValue("pwd-secret")).build();

        assertThat(task.toString().contains("super-secret") || task.toString().contains("pwd-secret"), is(false));
    }
}
