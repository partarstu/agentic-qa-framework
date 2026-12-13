// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;
import org.quaia.core.utils.CommonUtils;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import static java.util.stream.Collectors.toUnmodifiableSet;

/** The settings of the API test execution agent: its HTTP client, request limits and guards, and authentication. */
@Singleton
public class ApiTestAgentConfig extends AgentConfig {

    public enum AuthType {
        NONE,
        BASIC,
        BEARER,
        API_TOKEN
    }

    private final ConfigProperty<String> targetBaseUri;
    private final ConfigProperty<Integer> proxyPort;
    private final ConfigProperty<String> proxyHost;
    private final ConfigProperty<Boolean> relaxedHttpsValidation;
    private final ConfigProperty<List<String>> outboundHostAllowlist;
    private final ConfigProperty<String> uploadBaseDir;
    private final ConfigProperty<String> apiSchemaFolder;
    private final ConfigProperty<String> defaultContentType;
    private final ConfigProperty<AuthType> defaultAuthType;
    private final ConfigProperty<String> basicAuthUsernameVariable;
    private final ConfigProperty<String> basicAuthPasswordVariable;
    private final ConfigProperty<String> bearerTokenVariable;
    private final ConfigProperty<String> apiKeyNameVariable;
    private final ConfigProperty<String> apiKeyValueVariable;

    @Inject
    public ApiTestAgentConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public ApiTestAgentConfig(@NotNull Function<String, String> environment) {
        super(environment);
        this.targetBaseUri = loadPropertyAsString("api.base.uri", "API_BASE_URI", false);
        this.proxyPort = loadPropertyAsInteger("api.proxy.port", "API_PROXY_PORT", false);
        this.proxyHost = loadPropertyAsString("api.proxy.host", "API_PROXY_HOST", false);
        this.relaxedHttpsValidation = loadPropertyAsFlag("api.relaxed.https.validation", "API_RELAXED_HTTPS_VALIDATION");
        this.outboundHostAllowlist = loadPropertyAsList("api.outbound.host.allowlist", "API_OUTBOUND_HOST_ALLOWLIST");
        this.uploadBaseDir = loadPropertyAsString("api.upload.base.dir", "API_UPLOAD_BASE_DIR", false);
        this.apiSchemaFolder = loadPropertyAsString("api.schema.folder", "API_SCHEMA_FOLDER", false);
        this.defaultContentType = loadPropertyAsString("api.default.content.type", "API_DEFAULT_CONTENT_TYPE", false);
        this.defaultAuthType = loadPropertyAsEnum("api.default.auth.type", "API_DEFAULT_AUTH_TYPE", AuthType.class);
        this.basicAuthUsernameVariable = loadPropertyAsString("api.auth.basic.username.env", "API_AUTH_BASIC_USERNAME_ENV", false);
        this.basicAuthPasswordVariable = loadPropertyAsString("api.auth.basic.password.env", "API_AUTH_BASIC_PASSWORD_ENV", false);
        this.bearerTokenVariable = loadPropertyAsString("api.auth.bearer.token.env", "API_AUTH_BEARER_TOKEN_ENV", false);
        this.apiKeyNameVariable = loadPropertyAsString("api.auth.apikey.name.env", "API_AUTH_APIKEY_NAME_ENV", false);
        this.apiKeyValueVariable = loadPropertyAsString("api.auth.apikey.value.env", "API_AUTH_APIKEY_VALUE_ENV", false);
    }

    public Optional<String> getTargetBaseUri() {
        return nonBlank(targetBaseUri);
    }

    public int getProxyPort() {
        return proxyPort.value();
    }

    public Optional<String> getProxyHost() {
        return nonBlank(proxyHost);
    }

    public boolean getRelaxedHttpsValidation() {
        return relaxedHttpsValidation.value();
    }

    /** Hosts explicitly permitted for outbound requests, in lower case; an empty set leaves only the SSRF range-blocking. */
    public Set<String> getOutboundHostAllowlist() {
        return outboundHostAllowlist.value().stream().map(host -> host.toLowerCase(Locale.ROOT)).collect(toUnmodifiableSet());
    }

    /** The base directory that file uploads are restricted to; empty when uploads are disabled. */
    public Optional<String> getUploadBaseDir() {
        return nonBlank(uploadBaseDir);
    }

    public String getApiSchemaFolder() {
        return apiSchemaFolder.value();
    }

    public String getDefaultContentType() {
        return defaultContentType.value();
    }

    public AuthType getDefaultAuthType() {
        return defaultAuthType.value();
    }

    /** The user name of basic authentication, from the environment variable that {@code API_AUTH_BASIC_USERNAME_ENV} names. */
    public Optional<String> getBasicAuthUsername() {
        return credentialIn(basicAuthUsernameVariable);
    }

    /** The password of basic authentication, from the environment variable that {@code API_AUTH_BASIC_PASSWORD_ENV} names. */
    public Optional<String> getBasicAuthPassword() {
        return credentialIn(basicAuthPasswordVariable);
    }

    /** The bearer token, from the environment variable that {@code API_AUTH_BEARER_TOKEN_ENV} names. */
    public Optional<String> getBearerToken() {
        return credentialIn(bearerTokenVariable);
    }

    /** The header name of API key authentication, from the environment variable that {@code API_AUTH_APIKEY_NAME_ENV} names. */
    public Optional<String> getApiKeyName() {
        return credentialIn(apiKeyNameVariable);
    }

    /** The API key, from the environment variable that {@code API_AUTH_APIKEY_VALUE_ENV} names. */
    public Optional<String> getApiKeyValue() {
        return credentialIn(apiKeyValueVariable);
    }

    private Optional<String> credentialIn(ConfigProperty<String> variable) {
        return getEnvironmentVariable(variable.value()).filter(CommonUtils::isNotBlank);
    }
}
