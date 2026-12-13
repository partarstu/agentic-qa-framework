// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.IdTokenCredentials;
import com.google.auth.oauth2.IdTokenProvider;
import com.google.common.base.Suppliers;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;

import static io.javalin.http.Header.AUTHORIZATION;
import static java.lang.String.CASE_INSENSITIVE_ORDER;
import static org.quaia.core.clients.HttpCalls.bearerAuthorization;

/**
 * Resolves the credential an OpenAI-compatible endpoint expects, keeping the configured key for any endpoint not served by Cloud
 * Run, and the access tokens of the Google Cloud APIs. Both come from the application default credentials, because Cloud Run
 * authenticates through IAM with tokens that live at most an hour.
 */
public final class CloudRunCredentials {
    private static final String CLOUD_RUN_HOST_SUFFIX = ".run.app";
    private static final String MISSING_ID_TOKEN_PROVIDER_MESSAGE =
            "No application default credentials able to issue an identity token for %s. Run 'gcloud auth application-default " +
                    "login --impersonate-service-account=<invoker service account>' or point GOOGLE_APPLICATION_CREDENTIALS at " +
                    "its key file.";
    private static final String CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform";
    private static final String MISSING_CREDENTIALS_MESSAGE = """
            No application default credentials found. Run 'gcloud auth application-default login' or point \
            GOOGLE_APPLICATION_CREDENTIALS at a service account key file.""";

    private CloudRunCredentials() {
    }

    /**
     * Returns an identity token scoped to the Cloud Run service behind {@code endpoint}, or {@code configuredApiKey} for any
     * other endpoint.
     */
    public static @NotNull String resolve(@NotNull String endpoint, @NotNull String configuredApiKey) {
        return cloudRunAudience(endpoint)
                .map(audience -> currentToken(identityTokenCredentials(audience), audience))
                .orElse(configuredApiKey);
    }

    public static boolean isServedByCloudRun(@NotNull String endpoint) {
        return cloudRunAudience(endpoint).isPresent();
    }

    /**
     * Returns {@code httpClientBuilder} for an endpoint not served by Cloud Run, and otherwise a builder of clients that sign every
     * request with an identity token for the service, refreshed once it expires.
     */
    public static @NotNull HttpClientBuilder signingForCloudRun(@NotNull String endpoint, @NotNull HttpClientBuilder httpClientBuilder) {
        return cloudRunAudience(endpoint)
                .<HttpClientBuilder>map(audience ->
                        new IdentityTokenSigningHttpClient.Builder(httpClientBuilder, identityTokenCredentials(audience), audience))
                .orElse(httpClientBuilder);
    }

    /**
     * A source of access tokens of the application default credentials for the Google Cloud APIs, e.g. the Cloud Run Admin API; the
     * credentials are loaded with the first token, and a token is refreshed once it expires.
     */
    public static @NotNull Supplier<String> cloudPlatformAccessTokens() {
        Supplier<GoogleCredentials> credentials = Suppliers.memoize(CloudRunCredentials::cloudPlatformCredentials);
        return () -> currentAccessToken(credentials.get());
    }

    static @NotNull String currentAccessToken(@NotNull GoogleCredentials credentials) {
        try {
            credentials.refreshIfExpired();
            return credentials.getAccessToken().getTokenValue();
        } catch (IOException e) {
            throw new IllegalStateException("Could not refresh the access token of the application default credentials", e);
        }
    }

    private static GoogleCredentials cloudPlatformCredentials() {
        try {
            return GoogleCredentials.getApplicationDefault().createScoped(CLOUD_PLATFORM_SCOPE);
        } catch (IOException e) {
            throw new IllegalStateException(MISSING_CREDENTIALS_MESSAGE, e);
        }
    }

    static @NotNull String currentToken(@NotNull IdTokenCredentials credentials, @NotNull String audience) {
        try {
            credentials.refreshIfExpired();
            return credentials.getIdToken().getTokenValue();
        } catch (IOException e) {
            var message = "Could not refresh the identity token for %s".formatted(audience);
            throw new IllegalStateException(message, e);
        }
    }

    private static Optional<String> cloudRunAudience(String endpoint) {
        var endpointUri = URI.create(endpoint);
        var host = endpointUri.getHost();
        if (host == null || !host.endsWith(CLOUD_RUN_HOST_SUFFIX)) {
            return Optional.empty();
        }
        return Optional.of("%s://%s".formatted(endpointUri.getScheme(), host));
    }

    /** Credentials able to issue identity tokens for the audience, refreshed once so that missing credentials fail at once. */
    private static IdTokenCredentials identityTokenCredentials(String audience) {
        try {
            if (!(GoogleCredentials.getApplicationDefault() instanceof IdTokenProvider idTokenProvider)) {
                throw new IllegalStateException(MISSING_ID_TOKEN_PROVIDER_MESSAGE.formatted(audience));
            }
            var idTokenCredentials = IdTokenCredentials.newBuilder()
                    .setIdTokenProvider(idTokenProvider)
                    .setTargetAudience(audience)
                    .build();
            idTokenCredentials.refreshIfExpired();
            return idTokenCredentials;
        } catch (IOException e) {
            var message = MISSING_ID_TOKEN_PROVIDER_MESSAGE.formatted(audience);
            throw new IllegalStateException(message, e);
        }
    }

    /**
     * Signs every request with the current identity token of a Cloud Run service, refreshing it once it expires, because the
     * token lives at most an hour while a model client is kept far longer. Thread-safe: the credentials refresh under their own lock.
     */
    static final class IdentityTokenSigningHttpClient implements HttpClient {

        private final HttpClient delegate;
        private final IdTokenCredentials credentials;
        private final String audience;

        IdentityTokenSigningHttpClient(@NotNull HttpClient delegate, @NotNull IdTokenCredentials credentials, @NotNull String audience) {
            this.delegate = delegate;
            this.credentials = credentials;
            this.audience = audience;
        }

        @Override
        public SuccessfulHttpResponse execute(HttpRequest request) {
            return delegate.execute(signed(request));
        }

        @Override
        public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
            delegate.execute(signed(request), parser, listener);
        }

        private HttpRequest signed(HttpRequest request) {
            var headers = new TreeMap<String, List<String>>(CASE_INSENSITIVE_ORDER);
            headers.putAll(request.headers());
            headers.put(AUTHORIZATION, List.of(bearerAuthorization(CloudRunCredentials.currentToken(credentials, audience))));
            return HttpRequest.builder()
                    .method(request.method())
                    .url(request.url())
                    .headers(headers)
                    .formDataFields(request.formDataFields())
                    .formDataFiles(request.formDataFiles())
                    .body(request.body())
                    .build();
        }

        static final class Builder implements HttpClientBuilder {
            private final HttpClientBuilder delegate;
            private final IdTokenCredentials credentials;
            private final String audience;

            Builder(@NotNull HttpClientBuilder delegate, @NotNull IdTokenCredentials credentials, @NotNull String audience) {
                this.delegate = delegate;
                this.credentials = credentials;
                this.audience = audience;
            }

            @Override
            public Duration connectTimeout() {
                return delegate.connectTimeout();
            }

            @Override
            public HttpClientBuilder connectTimeout(Duration timeout) {
                delegate.connectTimeout(timeout);
                return this;
            }

            @Override
            public Duration readTimeout() {
                return delegate.readTimeout();
            }

            @Override
            public HttpClientBuilder readTimeout(Duration timeout) {
                delegate.readTimeout(timeout);
                return this;
            }

            @Override
            public HttpClient build() {
                return new IdentityTokenSigningHttpClient(delegate.build(), credentials, audience);
            }
        }
    }
}
