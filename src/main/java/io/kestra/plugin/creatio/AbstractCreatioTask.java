package io.kestra.plugin.creatio;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractCreatioTask extends Task implements CreatioConnectionInterface {
    @Schema(
        title = "Creatio base URL",
        description = """
            URL of the Creatio instance, for example `https://my-instance.creatio.com`. A trailing slash is ignored."""
    )
    @NotNull
    @PluginProperty(group = "connection")
    protected Property<String> baseUrl;

    @Schema(
        title = "OData path",
        description = """
            Path of the OData service, relative to `baseUrl`. Defaults to `/0/odata` with `V4`, used by .NET Framework instances; instances running on .NET usually serve `/odata` instead. \
            Defaults to `/0/ServiceModel/EntityDataService.svc` with `V3`."""
    )
    @PluginProperty(group = "connection")
    protected Property<String> odataPath;

    @Schema(
        title = "OData version",
        description = """
            Version of the Creatio OData service: `V4` (default) or `V3`. \
            `V3` talks to the legacy OData 3 service (Atom XML), where each row is written with its own request instead of a `$batch`, \
            and `entity` gets the `Collection` suffix. Filters, `orderBy` and `expand` must then use OData 3 syntax, for example `substringof('Acme', Name)` instead of `contains(Name, 'Acme')`."""
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    protected Property<ODataVersion> odataVersion = Property.ofValue(ODataVersion.V4);

    @Schema(
        title = "Identity Service URL",
        description = """
            URL of the Creatio Identity Service, the value of the `OAuth20IdentityServerUrl` system setting. Required with `clientId`."""
    )
    @PluginProperty(group = "connection")
    protected Property<String> identityServiceUrl;

    @Schema(
        title = "OAuth client ID",
        description = """
            Client ID for the OAuth 2.0 client credentials flow, which is the default authentication. Requests run as the technical user linked to the OAuth client, so its permissions limit what the task can read and write."""
    )
    @PluginProperty(group = "connection")
    protected Property<String> clientId;

    @Schema(title = "OAuth client secret", description = """
        Client secret for the OAuth 2.0 client credentials flow.""")
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    protected Property<String> clientSecret;

    @Schema(
        title = "Username",
        description = """
            User name for forms authentication. Used only when `clientId` is not set; mostly useful for on-site installations without an Identity Service."""
    )
    @PluginProperty(group = "connection")
    protected Property<String> username;

    @Schema(title = "Password", description = """
        Password for forms authentication.""")
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    protected Property<String> password;

    @Schema(title = "HTTP options", description = """
        Timeouts, proxy and TLS options of the HTTP client.""")
    @PluginProperty(group = "advanced")
    protected HttpConfiguration options;
}
