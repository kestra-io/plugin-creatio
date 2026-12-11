package io.kestra.plugin.creatio;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.property.Property;

/**
 * Connection properties shared by every task and trigger. A task and a trigger cannot share a superclass,
 * so both declare these fields and expose them through this interface.
 */
public interface CreatioConnectionInterface {
    Property<String> getBaseUrl();

    Property<String> getOdataPath();

    Property<String> getIdentityServiceUrl();

    Property<String> getClientId();

    Property<String> getClientSecret();

    Property<String> getUsername();

    Property<String> getPassword();

    HttpConfiguration getOptions();
}
