package io.kestra.plugin.creatio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.kestra.plugin.creatio.BatchRequestBuilder.JSON_CONTENT_TYPE;

/**
 * One authenticated session against a Creatio instance, scoped to a single {@code run()} or {@code evaluate()}.
 * Tokens and cookies live only in this object and are redacted from every message it produces.
 */
final class CreatioConnection implements Closeable {
    static final String DEFAULT_ODATA_PATH = "/0/odata";

    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();
    private static final Pattern ENTITY_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final int MAX_RETRIES = 3;
    private static final long BACKOFF_MILLIS = 500;
    private static final List<String> CSRF_COOKIES = List.of("CRT_CSRF", "BPMCSRF");

    record Response(int status, String body) {
        boolean ok() {
            return status >= 200 && status < 300;
        }

        JsonNode json() {
            if (StringUtils.isBlank(body)) {
                throw new CreatioException("Empty response from Creatio (HTTP " + status + ")");
            }
            try {
                return MAPPER.readTree(body);
            } catch (IOException e) {
                throw new CreatioException("Creatio returned a response that is not valid JSON (HTTP " + status + ")", e);
            }
        }
    }

    private final Logger logger;
    private final HttpClient client;
    private final URI baseUri;
    private final String odataRoot;
    private final String identityServiceUrl;
    private final String clientId;
    private final String clientSecret;
    private final String username;
    private final String password;

    private String accessToken;
    private final Map<String, String> cookies = new LinkedHashMap<>();
    private String csrfName;
    private String csrfValue;

    private CreatioConnection(RunContext runContext, HttpClient client, URI baseUri, String odataPath, String identityServiceUrl,
                              String clientId, String clientSecret, String username, String password) {
        this.logger = runContext.logger();
        this.client = client;
        this.baseUri = baseUri;
        this.odataRoot = StringUtils.stripEnd(baseUri.toString(), "/") + "/" + StringUtils.strip(odataPath, "/");
        this.identityServiceUrl = identityServiceUrl;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.username = username;
        this.password = password;
    }

    static CreatioConnection open(RunContext runContext, CreatioConnectionInterface properties) throws Exception {
        var rBaseUrl = render(runContext, properties.getBaseUrl());
        if (StringUtils.isBlank(rBaseUrl)) {
            throw new IllegalArgumentException("`baseUrl` is required, for example https://my-instance.creatio.com");
        }
        var baseUri = URI.create(StringUtils.stripEnd(rBaseUrl.trim(), "/"));
        if (baseUri.getScheme() == null || !baseUri.getScheme().startsWith("http")) {
            throw new IllegalArgumentException("`baseUrl` must start with http:// or https://, got: " + rBaseUrl);
        }

        var rOdataPath = runContext.render(properties.getOdataPath()).as(String.class).orElse(DEFAULT_ODATA_PATH);
        var rClientId = render(runContext, properties.getClientId());
        var rClientSecret = render(runContext, properties.getClientSecret());
        var rIdentityUrl = render(runContext, properties.getIdentityServiceUrl());
        var rUsername = render(runContext, properties.getUsername());
        var rPassword = render(runContext, properties.getPassword());

        if (StringUtils.isNotBlank(rClientId)) {
            if (StringUtils.isBlank(rClientSecret) || StringUtils.isBlank(rIdentityUrl)) {
                throw new IllegalArgumentException("OAuth 2.0 authentication needs `clientId`, `clientSecret` and `identityServiceUrl` (the OAuth20IdentityServerUrl system setting) together");
            }
        } else if (StringUtils.isBlank(rUsername) || StringUtils.isBlank(rPassword)) {
            throw new IllegalArgumentException("No credentials set: provide `clientId` + `clientSecret` + `identityServiceUrl` for OAuth 2.0 client credentials, or `username` + `password` for forms authentication");
        }

        var configuration = properties.getOptions() == null ? HttpConfiguration.builder().build() : properties.getOptions().toBuilder().build();
        configuration.setAllowFailed(Property.ofValue(true));
        var client = HttpClient.builder().runContext(runContext).configuration(configuration).build();

        return new CreatioConnection(runContext, client, baseUri, rOdataPath, StringUtils.stripEnd(StringUtils.defaultString(rIdentityUrl).trim(), "/"),
            rClientId, rClientSecret, rUsername, rPassword);
    }

    private static String render(RunContext runContext, Property<String> property) throws Exception {
        return runContext.render(property).as(String.class).orElse(null);
    }

    static String validEntity(String entity) {
        if (entity == null || !ENTITY_NAME.matcher(entity).matches()) {
            throw new IllegalArgumentException("`entity` must be an OData collection name such as Contact or UsrMyObject, got: " + entity);
        }
        return entity;
    }

    boolean usesOAuth() {
        return StringUtils.isNotBlank(clientId);
    }

    URI odataUri(String path, Map<String, String> query) {
        var url = new StringBuilder(odataRoot).append('/').append(path);
        var parts = new ArrayList<String>();
        query.forEach((name, value) -> {
            if (value != null) {
                parts.add(name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"));
            }
        });
        if (!parts.isEmpty()) {
            url.append('?').append(String.join("&", parts));
        }
        return URI.create(url.toString());
    }

    Response get(String path, Map<String, String> query) {
        return send("GET", odataUri(path, query), null, Map.of());
    }

    /**
     * Follows an {@code @odata.nextLink}; it must stay on the configured host so the credentials never leave it.
     */
    Response getNextLink(String link) {
        var uri = baseUri.resolve(link);
        if (!StringUtils.equalsIgnoreCase(uri.getHost(), baseUri.getHost()) || uri.getPort() != baseUri.getPort()) {
            throw new CreatioException("Refusing to follow an @odata.nextLink that points to another host than baseUrl");
        }
        return send("GET", uri, null, Map.of());
    }

    Response post(String path, String body) {
        return send("POST", odataUri(path, Map.of()), body, Map.of());
    }

    List<BatchRequestBuilder.SubResult> batch(List<BatchRequestBuilder.SubRequest> requests, boolean continueOnError) {
        var headers = continueOnError ? Map.of("Prefer", "continue-on-error") : Map.<String, String>of();
        var response = send("POST", odataUri("$batch", Map.of()), BatchRequestBuilder.build(requests, continueOnError), headers);
        requireSuccess(response, "the $batch request");
        return BatchRequestBuilder.parse(response.json(), requests.size());
    }

    void requireSuccess(Response response, String action) {
        if (response.ok()) {
            return;
        }
        var detail = BatchRequestBuilder.errorMessage(safeJson(response.body()));
        var message = switch (response.status()) {
            case 401 -> "Creatio rejected the credentials for " + action + " (HTTP 401) even after authenticating again. Check the OAuth client or user and its permissions";
            case 403 -> usesOAuth()
                ? "Creatio refused " + action + " (HTTP 403). Check that the technical user linked to the OAuth client can access this object"
                : "Creatio refused " + action + " (HTTP 403). With forms authentication this usually means an invalid CSRF value; the header sent was '" + csrfName + "'. Check the user's permissions as well";
            case 404 -> "Creatio returned HTTP 404 for " + action + ". Check the entity (collection) name and `odataPath` (/0/odata on .NET Framework instances, /odata on .NET)";
            default -> "Creatio returned HTTP " + response.status() + " for " + action;
        };
        throw new CreatioException(redact(message + ": " + detail));
    }

    private static JsonNode safeJson(String body) {
        try {
            return StringUtils.isBlank(body) ? null : MAPPER.readTree(body);
        } catch (IOException e) {
            return MAPPER.getNodeFactory().textNode(body);
        }
    }

    private Response send(String method, URI uri, String body, Map<String, String> extraHeaders) {
        var reauthenticated = false;
        for (var attempt = 0; ; attempt++) {
            authenticate();
            var response = execute(method, uri, body, extraHeaders);
            if (response.status() == 401 && !reauthenticated) {
                reauthenticated = true;
                logger.debug("Creatio answered 401, authenticating again");
                accessToken = null;
                cookies.clear();
                continue;
            }
            if ((response.status() == 429 || response.status() == 503) && attempt < MAX_RETRIES) {
                var delay = BACKOFF_MILLIS << attempt;
                logger.warn("Creatio answered HTTP {}, retrying in {} ms", response.status(), delay);
                sleep(delay);
                continue;
            }
            return response;
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CreatioException("Interrupted while waiting to retry a Creatio request", e);
        }
    }

    private Response execute(String method, URI uri, String body, Map<String, String> extraHeaders) {
        var builder = HttpRequest.builder().uri(uri).method(method).addHeader("Accept", "application/json");
        if (usesOAuth()) {
            builder.addHeader("Authorization", "Bearer " + accessToken);
        } else {
            builder.addHeader("Cookie", cookieHeader());
            builder.addHeader("ForceUseSession", "true");
            builder.addHeader(csrfName, csrfValue);
        }
        extraHeaders.forEach(builder::addHeader);
        if (body != null) {
            builder.addHeader("Content-Type", JSON_CONTENT_TYPE);
            builder.body(HttpRequest.StringRequestBody.builder().content(body).contentType("application/json").charset(StandardCharsets.UTF_8).build());
        }
        return call(builder.build());
    }

    private Response call(HttpRequest request) {
        try {
            var response = client.request(request, String.class);
            return new Response(response.getStatus().getCode(), response.getBody());
        } catch (Exception e) {
            throw new CreatioException(redact("Could not reach Creatio at " + request.getUri().getHost() + ": " + e.getMessage()), e);
        }
    }

    private void authenticate() {
        if (usesOAuth() ? accessToken != null : csrfValue != null && !cookies.isEmpty()) {
            return;
        }
        if (usesOAuth()) {
            fetchToken();
        } else {
            login();
        }
    }

    private void fetchToken() {
        var form = new LinkedHashMap<String, Object>();
        form.put("grant_type", "client_credentials");
        form.put("client_id", clientId);
        form.put("client_secret", clientSecret);
        var response = call(HttpRequest.builder()
            .uri(URI.create(identityServiceUrl + "/connect/token"))
            .method("POST")
            .addHeader("Accept", "application/json")
            .body(HttpRequest.UrlEncodedRequestBody.of(form))
            .build());
        var json = safeJson(response.body());
        if (response.status() != 200 || json == null || !json.path("access_token").isTextual()) {
            var error = json == null ? "" : json.path("error").asText("");
            throw new CreatioException("OAuth token request failed with HTTP " + response.status()
                + (error.isEmpty() ? "" : " (" + error + ")") + ". Check `clientId`, `clientSecret` and `identityServiceUrl`");
        }
        accessToken = json.get("access_token").asText();
        logger.debug("Obtained a Creatio OAuth access token");
    }

    private void login() {
        var payload = MAPPER.createObjectNode().put("UserName", username).put("UserPassword", password).toString();
        var request = HttpRequest.builder()
            .uri(URI.create(StringUtils.stripEnd(baseUri.toString(), "/") + "/ServiceModel/AuthService.svc/Login"))
            .method("POST")
            .addHeader("Accept", "application/json")
            .addHeader("ForceUseSession", "true")
            .body(HttpRequest.StringRequestBody.builder().content(payload).contentType("application/json").charset(StandardCharsets.UTF_8).build())
            .build();
        try {
            var response = client.request(request, String.class);
            var json = safeJson(response.getBody());
            if (response.getStatus().getCode() != 200 || json == null) {
                throw new CreatioException("Forms login failed with HTTP " + response.getStatus().getCode() + ". Check `baseUrl`");
            }
            if (json.path("Code").asInt(-1) != 0) {
                throw new CreatioException(redact("Forms login failed (Code " + json.path("Code").asText() + "): " + json.path("Message").asText("no message")));
            }
            response.getHeaders().allValues("set-cookie").forEach(this::storeCookie);
            csrfName = CSRF_COOKIES.stream().filter(cookies::containsKey).findFirst()
                .orElseThrow(() -> new CreatioException("Forms login succeeded but Creatio sent no CRT_CSRF or BPMCSRF cookie, so write requests cannot be authorized"));
            csrfValue = cookies.get(csrfName);
            logger.debug("Forms login succeeded, CSRF header is {}", csrfName);
        } catch (CreatioException e) {
            throw e;
        } catch (Exception e) {
            throw new CreatioException(redact("Could not reach Creatio for forms login: " + e.getMessage()), e);
        }
    }

    private void storeCookie(String setCookie) {
        var pair = StringUtils.substringBefore(setCookie, ";");
        var name = StringUtils.substringBefore(pair, "=").trim();
        if (!name.isEmpty() && pair.contains("=")) {
            cookies.put(name, StringUtils.substringAfter(pair, "=").trim());
        }
    }

    private String cookieHeader() {
        var parts = new ArrayList<String>();
        cookies.forEach((name, value) -> parts.add(name + "=" + value));
        return String.join("; ", parts);
    }

    String redact(String message) {
        var result = message;
        for (var secret : redactions()) {
            if (StringUtils.isNotBlank(secret)) {
                result = result.replace(secret, "***");
            }
        }
        return result;
    }

    private List<String> redactions() {
        var secrets = new ArrayList<String>(List.of(StringUtils.defaultString(accessToken), StringUtils.defaultString(clientSecret), StringUtils.defaultString(password)));
        secrets.addAll(cookies.values());
        return secrets;
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
