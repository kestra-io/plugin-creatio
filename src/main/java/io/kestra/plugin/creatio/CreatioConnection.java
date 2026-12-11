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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

final class CreatioConnection implements Closeable {
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();
    private static final Pattern ENTITY_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final int MAX_RETRIES = 3;
    private static final long BACKOFF_MILLIS = 500;
    private static final List<String> CSRF_COOKIES = List.of("CRT_CSRF", "BPMCSRF");

    record Response(int status, String body, String location) {
        Response(int status, String body) {
            this(status, body, null);
        }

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
    private final ODataDialect dialect;
    private final String odataRoot;
    private final String identityServiceUrl;
    private final String clientId;
    private final String clientSecret;
    private final String username;
    private final String password;

    private final Map<String, Map<String, String>> fieldTypes = new HashMap<>();
    private String accessToken;
    private final Map<String, String> cookies = new LinkedHashMap<>();
    private String csrfName;
    private String csrfValue;

    private CreatioConnection(RunContext runContext, HttpClient client, URI baseUri, ODataDialect dialect, String odataPath, String identityServiceUrl,
                              String clientId, String clientSecret, String username, String password) {
        this.logger = runContext.logger();
        this.client = client;
        this.baseUri = baseUri;
        this.dialect = dialect;
        this.odataRoot = StringUtils.stripEnd(baseUri.toString(), "/") + "/" + StringUtils.strip(StringUtils.defaultIfBlank(odataPath, dialect.defaultPath()), "/");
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

        var dialect = runContext.render(properties.getOdataVersion()).as(ODataVersion.class).orElse(ODataVersion.V4).dialect();
        var rOdataPath = render(runContext, properties.getOdataPath());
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

        return new CreatioConnection(runContext, client, baseUri, dialect, rOdataPath, StringUtils.stripEnd(StringUtils.defaultString(rIdentityUrl).trim(), "/"),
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

    ODataDialect dialect() {
        return dialect;
    }

    Logger logger() {
        return logger;
    }

    String collection(String entity) {
        return dialect.collection(entity);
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

    Response getNextLink(String link) {
        return send("GET", sameOrigin(baseUri, link), null, Map.of());
    }

    // The token or cookies are replayed on this request, so scheme, host and port must all match baseUrl.
    static URI sameOrigin(URI base, String link) {
        var uri = base.resolve(link);
        if (!StringUtils.equalsIgnoreCase(uri.getScheme(), base.getScheme())
            || !StringUtils.equalsIgnoreCase(uri.getHost(), base.getHost())
            || effectivePort(uri) != effectivePort(base)) {
            throw new CreatioException("Refusing to follow an @odata.nextLink that points to another scheme, host or port than baseUrl");
        }
        return uri;
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    Response request(String method, String path, String body) {
        return send(method, odataUri(path, Map.of()), body, Map.of());
    }

    List<BatchRequestBuilder.SubResult> write(List<BatchRequestBuilder.SubRequest> requests, boolean continueOnError) {
        return dialect.write(this, requests, continueOnError);
    }

    List<BatchRequestBuilder.SubResult> batch(List<BatchRequestBuilder.SubRequest> requests, boolean continueOnError) {
        var headers = continueOnError ? Map.of("Prefer", "continue-on-error") : Map.<String, String>of();
        var response = send("POST", odataUri("$batch", Map.of()), BatchRequestBuilder.build(requests, continueOnError), headers);
        requireSuccess(response, "the $batch request");
        return BatchRequestBuilder.parse(response.json(), requests.size());
    }

    Map<String, String> fieldTypes(String entity) {
        return fieldTypes.computeIfAbsent(entity, this::loadFieldTypes);
    }

    private Map<String, String> loadFieldTypes(String entity) {
        try {
            return streamMetadata(entity);
        } catch (CreatioException e) {
            if (e.fatal()) {
                throw e;
            }
            logger.warn("Could not read the column types of {} from $metadata, falling back to guessing them from the values: {}", entity, e.getMessage());
        } catch (Exception e) {
            logger.warn("Could not parse the column types of {} from $metadata, falling back to guessing them from the values: {}", entity, e.getMessage());
        }
        return Map.of();
    }

    private Map<String, String> streamMetadata(String entity) throws Exception {
        var uri = odataUri("$metadata", Map.of());
        var reauthenticated = false;
        for (var attempt = 0; ; attempt++) {
            authenticate();
            var status = new AtomicInteger();
            var types = new AtomicReference<Map<String, String>>();
            var failure = new AtomicReference<Exception>();
            try {
                client.request(buildRequest("GET", uri, null, Map.of("Accept", "application/xml")), response -> {
                    status.set(response.getStatus().getCode());
                    if (status.get() < 200 || status.get() >= 300) {
                        return;
                    }
                    try {
                        types.set(EdmMetadata.fieldTypes(response.getBody(), entity));
                    } catch (Exception e) {
                        failure.set(e);
                    }
                });
            } catch (Exception e) {
                throw new CreatioException(redact("Could not reach Creatio at " + uri.getHost() + ": " + e.getMessage()), e);
            }
            if (status.get() == 401 && !reauthenticated) {
                reauthenticated = true;
                accessToken = null;
                cookies.clear();
                continue;
            }
            if ((status.get() == 429 || status.get() == 503) && attempt < MAX_RETRIES) {
                var delay = BACKOFF_MILLIS << attempt;
                logger.warn("Creatio answered HTTP {}, retrying in {} ms", status.get(), delay);
                sleep(delay);
                continue;
            }
            if (failure.get() != null) {
                throw failure.get();
            }
            requireSuccess(new Response(status.get(), null), "reading $metadata");
            return types.get();
        }
    }

    void requireSuccess(Response response, String action) {
        if (response.ok()) {
            return;
        }
        var detail = dialect.errorMessage(response.body());
        var tooLong = response.status() == 414 || (response.status() == 404 && StringUtils.contains(response.body(), "404.15"));
        var message = tooLong ? "Creatio refused " + action + " because the request URL is too long. Lower `chunkSize`" : switch (response.status()) {
            case 401 -> "Creatio rejected the credentials for " + action + " (HTTP 401) even after authenticating again. Check the OAuth client or user and its permissions";
            case 403 -> usesOAuth()
                ? "Creatio refused " + action + " (HTTP 403). Check that the technical user linked to the OAuth client can access this object"
                : "Creatio refused " + action + " (HTTP 403). With forms authentication this usually means an invalid CSRF value; the header sent was '" + csrfName + "'. Check the user's permissions as well";
            case 404 -> "Creatio returned HTTP 404 for " + action + ". " + dialect.notFoundHint();
            default -> "Creatio returned HTTP " + response.status() + " for " + action;
        };
        throw new CreatioException(redact(message + ": " + detail), response.status(), response.status() == 401, null);
    }

    static JsonNode safeJson(String body) {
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
        return call(buildRequest(method, uri, body, extraHeaders));
    }

    private HttpRequest buildRequest(String method, URI uri, String body, Map<String, String> extraHeaders) {
        var builder = HttpRequest.builder().uri(uri).method(method).addHeader("Accept", extraHeaders.getOrDefault("Accept", dialect.acceptHeader()));
        if (usesOAuth()) {
            builder.addHeader("Authorization", "Bearer " + accessToken);
        } else {
            builder.addHeader("Cookie", cookieHeader());
            builder.addHeader("ForceUseSession", "true");
            builder.addHeader(csrfName, csrfValue);
        }
        extraHeaders.forEach((name, value) -> {
            if (!name.equals("Accept")) {
                builder.addHeader(name, value);
            }
        });
        if (body != null) {
            builder.addHeader("Content-Type", dialect.contentType());
            builder.body(HttpRequest.StringRequestBody.builder().content(body).contentType("application/json").charset(StandardCharsets.UTF_8).build());
        }
        return builder.build();
    }

    private Response call(HttpRequest request) {
        try {
            var response = client.request(request, String.class);
            return new Response(response.getStatus().getCode(), response.getBody(), response.getHeaders().firstValue("location").orElse(null));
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
            throw CreatioException.authentication("OAuth token request failed with HTTP " + response.status()
                + (error.isEmpty() ? "" : " (" + error + ")") + ". Check `clientId`, `clientSecret` and `identityServiceUrl`", response.status());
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
                throw CreatioException.authentication("Forms login failed with HTTP " + response.getStatus().getCode() + ". Check `baseUrl`", response.getStatus().getCode());
            }
            if (json.path("Code").asInt(-1) != 0) {
                throw CreatioException.authentication(redact("Forms login failed (Code " + json.path("Code").asText() + "): " + json.path("Message").asText("no message")), null);
            }
            response.getHeaders().allValues("set-cookie").forEach(this::storeCookie);
            csrfName = CSRF_COOKIES.stream().filter(cookies::containsKey).findFirst()
                .orElseThrow(() -> CreatioException.authentication("Forms login succeeded but Creatio sent no CRT_CSRF or BPMCSRF cookie, so write requests cannot be authorized", null));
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
