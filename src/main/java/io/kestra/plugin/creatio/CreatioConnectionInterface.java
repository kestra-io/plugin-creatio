package io.kestra.plugin.creatio;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.property.Property;

public interface CreatioConnectionInterface {
    Property<String> getBaseUrl();

    Property<String> getOdataPath();

    Property<ODataVersion> getOdataVersion();

    Property<String> getIdentityServiceUrl();

    Property<String> getClientId();

    Property<String> getClientSecret();

    Property<String> getUsername();

    Property<String> getPassword();

    HttpConfiguration getOptions();
}
