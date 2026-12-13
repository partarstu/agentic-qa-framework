// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.IdToken;
import com.google.auth.oauth2.IdTokenCredentials;
import com.google.auth.oauth2.IdTokenProvider;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quaia.core.model.CloudRunCredentials.IdentityTokenSigningHttpClient;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class CloudRunCredentialsTest {
    private static final String CLOUD_RUN_ORIGIN = "https://qwen-3-8-123456.europe-west4.run.app";
    private static final String CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform";

    @Test
    void resolve_shouldKeepTheConfiguredKey_whenTheEndpointIsNotServedByCloudRun() {
        assertThat(CloudRunCredentials.resolve("http://localhost:8080/v1/", "local-key")).isEqualTo("local-key");
    }

    @Test
    void resolve_shouldMintAnIdentityTokenForTheServiceOrigin_whenTheEndpointIsServedByCloudRun() throws IOException {
        var credentials = mock(GoogleCredentials.class, withSettings().extraInterfaces(IdTokenProvider.class));
        var identityToken = IdToken.create(unsignedJwtExpiringAt(Instant.now().plusSeconds(3600)));
        when(((IdTokenProvider) credentials).idTokenWithAudience(eq(CLOUD_RUN_ORIGIN), any())).thenReturn(identityToken);

        try (var googleCredentials = mockStatic(GoogleCredentials.class)) {
            googleCredentials.when(GoogleCredentials::getApplicationDefault).thenReturn(credentials);

            assertThat(CloudRunCredentials.resolve(CLOUD_RUN_ORIGIN + "/v1/", "")).isEqualTo(identityToken.getTokenValue());
        }
    }

    @Test
    void signingForCloudRun_shouldKeepTheBuilder_whenTheEndpointIsNotServedByCloudRun() {
        var httpClientBuilder = mock(HttpClientBuilder.class);

        assertThat(CloudRunCredentials.signingForCloudRun("https://qwen.example.com/v1/", httpClientBuilder)).isSameAs(httpClientBuilder);
        assertThat(CloudRunCredentials.isServedByCloudRun("https://qwen.example.com/v1/")).isFalse();
    }

    @Test
    void signingForCloudRun_shouldSignWithIdentityTokens_whenTheEndpointIsServedByCloudRun() throws IOException {
        var credentials = mock(GoogleCredentials.class, withSettings().extraInterfaces(IdTokenProvider.class));
        var identityToken = IdToken.create(unsignedJwtExpiringAt(Instant.now().plusSeconds(3600)));
        when(((IdTokenProvider) credentials).idTokenWithAudience(eq(CLOUD_RUN_ORIGIN), any())).thenReturn(identityToken);

        try (var googleCredentials = mockStatic(GoogleCredentials.class)) {
            googleCredentials.when(GoogleCredentials::getApplicationDefault).thenReturn(credentials);

            assertThat(CloudRunCredentials.signingForCloudRun(CLOUD_RUN_ORIGIN + "/v1/", mock(HttpClientBuilder.class)))
                    .isInstanceOf(IdentityTokenSigningHttpClient.Builder.class);
        }
        assertThat(CloudRunCredentials.isServedByCloudRun(CLOUD_RUN_ORIGIN + "/v1/")).isTrue();
    }

    @Test
    void signingForCloudRun_shouldFailAtOnce_whenNoCredentialsCanIssueIdentityTokens() throws IOException {
        try (var googleCredentials = mockStatic(GoogleCredentials.class)) {
            googleCredentials.when(GoogleCredentials::getApplicationDefault).thenReturn(mock(GoogleCredentials.class));

            assertThatThrownBy(() -> CloudRunCredentials.signingForCloudRun(CLOUD_RUN_ORIGIN + "/v1/", mock(HttpClientBuilder.class)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(CLOUD_RUN_ORIGIN);
        }
    }

    @Test
    void cloudPlatformAccessTokens_shouldLoadTheScopedCredentialsWithTheFirstTokenOnly_andRefreshEachToken() throws IOException {
        var scoped = credentialsGiving("token-1");
        var credentials = mock(GoogleCredentials.class);
        when(credentials.createScoped(CLOUD_PLATFORM_SCOPE)).thenReturn(scoped);

        try (var googleCredentials = mockStatic(GoogleCredentials.class)) {
            googleCredentials.when(GoogleCredentials::getApplicationDefault).thenReturn(credentials);

            var tokens = CloudRunCredentials.cloudPlatformAccessTokens();
            googleCredentials.verifyNoInteractions();

            assertThat(tokens.get()).isEqualTo("token-1");
            assertThat(tokens.get()).isEqualTo("token-1");
            googleCredentials.verify(GoogleCredentials::getApplicationDefault, times(1));
            verify(scoped, times(2)).refreshIfExpired();
        }
    }

    @Test
    void cloudPlatformAccessTokens_shouldFailWithTheReason_andLoadTheCredentialsAgainWithTheNextToken() throws IOException {
        var scoped = credentialsGiving("token-2");
        var credentials = mock(GoogleCredentials.class);
        when(credentials.createScoped(CLOUD_PLATFORM_SCOPE)).thenReturn(scoped);

        try (var googleCredentials = mockStatic(GoogleCredentials.class)) {
            googleCredentials.when(GoogleCredentials::getApplicationDefault).thenThrow(new IOException("no credentials file"))
                    .thenReturn(credentials);
            var tokens = CloudRunCredentials.cloudPlatformAccessTokens();

            assertThatThrownBy(tokens::get).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("No application default credentials found.")
                    .hasCauseInstanceOf(IOException.class);
            assertThat(tokens.get()).isEqualTo("token-2");
        }
    }

    @Test
    void currentAccessToken_shouldFailWithTheReason_whenTheTokenCannotBeRefreshed() throws IOException {
        var credentials = mock(GoogleCredentials.class);
        var refreshFailure = new IOException("invalid_grant");
        doThrow(refreshFailure).when(credentials).refreshIfExpired();

        assertThatThrownBy(() -> CloudRunCredentials.currentAccessToken(credentials)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Could not refresh the access token of the application default credentials")
                .hasCause(refreshFailure);
    }

    private static GoogleCredentials credentialsGiving(String token) {
        var credentials = mock(GoogleCredentials.class);
        when(credentials.getAccessToken()).thenReturn(new AccessToken(token, null));
        return credentials;
    }

    private static String unsignedJwtExpiringAt(Instant expiry) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        var header = encoder.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(UTF_8));
        var claims = "{\"aud\":\"%s\",\"exp\":%d}".formatted(CLOUD_RUN_ORIGIN, expiry.getEpochSecond());
        var payload = encoder.encodeToString(claims.getBytes(UTF_8));
        var signature = encoder.encodeToString("signature".getBytes(UTF_8));
        return "%s.%s.%s".formatted(header, payload, signature);
    }

    @Nested
    class IdentityTokenSigningHttpClientTests {
        private static final String AUDIENCE = "https://qwen-3-8-123456.europe-west4.run.app";

        private final IdTokenProvider idTokenProvider = mock(IdTokenProvider.class);
        private final HttpClient delegate = mock(HttpClient.class);
        private final IdTokenCredentials credentials = IdTokenCredentials.newBuilder()
                .setIdTokenProvider(idTokenProvider)
                .setTargetAudience(AUDIENCE)
                .build();
        private final IdentityTokenSigningHttpClient client = new IdentityTokenSigningHttpClient(delegate, credentials, AUDIENCE);

        @Test
        void execute_shouldReplaceTheAuthorizationWithTheIdentityTokenAndKeepTheRestOfTheRequest() throws IOException {
            var token = tokenExpiringIn(Duration.ofHours(1));
            when(idTokenProvider.idTokenWithAudience(eq(AUDIENCE), any())).thenReturn(token);

            client.execute(request());

            var sent = sentRequests(1).getFirst();
            assertThat(sent.headers().get("Authorization")).containsExactly("Bearer %s".formatted(token.getTokenValue()));
            assertThat(sent.headers().get("Content-Type")).containsExactly("application/json");
            assertThat(sent.method()).isEqualTo(HttpMethod.POST);
            assertThat(sent.url()).isEqualTo(AUDIENCE + "/v1/chat/completions");
            assertThat(sent.body()).isEqualTo("{\"model\": \"qwen\"}");
        }

        @Test
        void execute_shouldMintTheTokenOnceAndReuseItWhileItIsValid() throws IOException {
            var token = tokenExpiringIn(Duration.ofHours(1));
            when(idTokenProvider.idTokenWithAudience(eq(AUDIENCE), any())).thenReturn(token);

            client.execute(request());
            client.execute(request());

            assertThat(sentRequests(2)).extracting(sent -> sent.headers().get("Authorization").getFirst())
                    .containsOnly("Bearer %s".formatted(token.getTokenValue()));
            verify(idTokenProvider, times(1)).idTokenWithAudience(eq(AUDIENCE), any());
        }

        @Test
        void execute_shouldRefreshTheToken_whenItHasExpired() throws IOException {
            var expiringToken = tokenExpiringIn(Duration.ofSeconds(30));
            var freshToken = tokenExpiringIn(Duration.ofHours(1));
            when(idTokenProvider.idTokenWithAudience(eq(AUDIENCE), any())).thenReturn(expiringToken, freshToken);

            client.execute(request());
            client.execute(request());

            assertThat(sentRequests(2)).extracting(sent -> sent.headers().get("Authorization").getFirst())
                    .containsExactly("Bearer %s".formatted(expiringToken.getTokenValue()),
                            "Bearer %s".formatted(freshToken.getTokenValue()));
        }

        @Test
        void executeWithServerSentEvents_shouldSignTheStreamedRequest() throws IOException {
            var token = tokenExpiringIn(Duration.ofHours(1));
            when(idTokenProvider.idTokenWithAudience(eq(AUDIENCE), any())).thenReturn(token);
            var parser = mock(ServerSentEventParser.class);
            var listener = mock(ServerSentEventListener.class);

            client.execute(request(), parser, listener);

            var captor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(delegate).execute(captor.capture(), eq(parser), eq(listener));
            assertThat(captor.getValue().headers().get("Authorization")).containsExactly("Bearer %s".formatted(token.getTokenValue()));
        }

        @Test
        void execute_shouldFailWithoutSendingTheRequest_whenNoTokenCanBeMinted() throws IOException {
            when(idTokenProvider.idTokenWithAudience(eq(AUDIENCE), any())).thenThrow(new IOException("metadata server unreachable"));

            assertThatThrownBy(() -> client.execute(request()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Could not refresh the identity token for %s".formatted(AUDIENCE))
                    .hasCauseInstanceOf(IOException.class);
            verify(delegate, times(0)).execute(any());
        }

        @Test
        void builder_shouldPassTheTimeoutsToTheWrappedBuilderAndBuildASigningClient() {
            var wrappedBuilder = mock(HttpClientBuilder.class);
            when(wrappedBuilder.connectTimeout()).thenReturn(Duration.ofSeconds(3));
            when(wrappedBuilder.readTimeout()).thenReturn(Duration.ofSeconds(60));
            var builder = new IdentityTokenSigningHttpClient.Builder(wrappedBuilder, credentials, AUDIENCE);

            var built = builder.connectTimeout(Duration.ofSeconds(3)).readTimeout(Duration.ofSeconds(60)).build();

            verify(wrappedBuilder).connectTimeout(Duration.ofSeconds(3));
            verify(wrappedBuilder).readTimeout(Duration.ofSeconds(60));
            assertThat(builder.connectTimeout()).isEqualTo(Duration.ofSeconds(3));
            assertThat(builder.readTimeout()).isEqualTo(Duration.ofSeconds(60));
            assertThat(built).isInstanceOf(IdentityTokenSigningHttpClient.class);
        }

        private List<HttpRequest> sentRequests(int expectedCount) {
            var captor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(delegate, times(expectedCount)).execute(captor.capture());
            return captor.getAllValues();
        }

        private static HttpRequest request() {
            return HttpRequest.builder()
                    .method(HttpMethod.POST)
                    .url(AUDIENCE + "/v1/chat/completions")
                    .addHeader("Authorization", "Bearer identity-token-signed")
                    .addHeader("Content-Type", "application/json")
                    .body("{\"model\": \"qwen\"}")
                    .build();
        }

        private static IdToken tokenExpiringIn(Duration lifetime) throws IOException {
            var encoder = Base64.getUrlEncoder().withoutPadding();
            var header = encoder.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(UTF_8));
            var claims = "{\"aud\":\"%s\",\"exp\":%d,\"jti\":\"%s\"}"
                    .formatted(AUDIENCE, Instant.now().plus(lifetime).getEpochSecond(), lifetime);
            var payload = encoder.encodeToString(claims.getBytes(UTF_8));
            var signature = encoder.encodeToString("signature".getBytes(UTF_8));
            return IdToken.create("%s.%s.%s".formatted(header, payload, signature));
        }
    }
}
