// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import io.javalin.Javalin;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.InboundCredentialCheck.Refusal;
import org.quaia.core.InboundCredentialCheck.Settings;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.InboundCredentialCheck.internalServiceKey;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class InboundCredentialCheckTest {
    private static final String SECRET = "s3cr3t-key";
    private static final String GUARDED_PATH = "/guarded";

    private final AtomicInteger routeCalls = new AtomicInteger();
    private Javalin server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @Nested
    class BearerToken {
        private Settings settings(@Nullable String token) {
            return new Settings("Authorization", "Bearer ", token, null, new Refusal(UNAUTHORIZED, null));
        }

        @Test
        void handle_shouldAnswerJavalinsUnauthorized_whenTheHeaderIsMissing() throws Exception {
            var response = post(settings(SECRET), null, null);

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.body()).isEqualTo("Unauthorized");
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void handle_shouldAnswerUnauthorized_whenTheTokenIsWrong() throws Exception {
            var response = post(settings(SECRET), "Authorization", "Bearer wrong-token");

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void handle_shouldAnswerUnauthorized_whenTheHeaderHasAnotherScheme() throws Exception {
            var response = post(settings(SECRET), "Authorization", "Basic %s".formatted(SECRET));

            assertThat(response.statusCode()).isEqualTo(401);
        }

        @Test
        void handle_shouldLetTheRequestThrough_whenTheTokenIsCorrect() throws Exception {
            var response = post(settings(SECRET), "Authorization", "Bearer %s".formatted(SECRET));

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(routeCalls).hasValue(1);
        }

        @Test
        void handle_shouldLetEveryRequestThrough_whenNoTokenIsConfigured() throws Exception {
            var response = post(settings(null), null, null);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(routeCalls).hasValue(1);
        }
    }

    @Nested
    class ApiKey {
        private Settings settings(@Nullable String key) {
            return new Settings("X-API-Key", "", key, new Refusal(SERVICE_UNAVAILABLE, "INTERNAL_SERVICE_API_KEY is not configured."),
                    new Refusal(UNAUTHORIZED, "Unauthorized"));
        }

        @Test
        void handle_shouldAnswerServiceUnavailable_whenNoKeyIsConfigured_evenWithAKey() throws Exception {
            var response = post(settings(null), "X-API-Key", SECRET);

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).isEqualTo("{\"detail\":\"INTERNAL_SERVICE_API_KEY is not configured.\"}");
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith(
                    "application/json"));
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void handle_shouldAnswerUnauthorizedDetail_whenTheKeyIsMissing() throws Exception {
            var response = post(settings(SECRET), null, null);

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.body()).isEqualTo("{\"detail\":\"Unauthorized\"}");
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void handle_shouldAnswerUnauthorizedDetail_whenTheKeyIsEmpty() throws Exception {
            var response = post(settings(SECRET), "X-API-Key", "");

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void handle_shouldAnswerUnauthorizedDetail_whenTheKeyIsWrong() throws Exception {
            var response = post(settings(SECRET), "X-API-Key", "%sx".formatted(SECRET));

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.body()).isEqualTo("{\"detail\":\"Unauthorized\"}");
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void handle_shouldAnswerUnauthorizedDetail_whenTheKeyIsNotAscii() throws Exception {
            var response = post(settings(SECRET), "X-API-Key", "s3cr3t-k\u00e9y");

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.body()).isEqualTo("{\"detail\":\"Unauthorized\"}");
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void handle_shouldLetTheRequestThrough_whenTheKeyIsCorrect() throws Exception {
            var response = post(settings(SECRET), "X-API-Key", SECRET);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(routeCalls).hasValue(1);
        }

        @Test
        void handle_shouldLogTheRefusalsErrorLine_onEachRefusedRequest() {
            var errorLine = "ORCHESTRATOR_API_KEY is not configured; rejecting request to protected endpoint.";
            var settings = new Settings("X-API-Key", "", null, new Refusal(SERVICE_UNAVAILABLE, "Server authentication is not configured.",
                    errorLine), new Refusal(UNAUTHORIZED, "Unauthorized"));

            var messages = loggedMessagesOf(InboundCredentialCheck.class, () -> {
                assertThat(postQuietly(settings, "X-API-Key", SECRET).statusCode()).isEqualTo(503);
                assertThat(postQuietly(settings, null, null).statusCode()).isEqualTo(503);
            });

            assertThat(messages).containsExactly(errorLine, errorLine);
        }

        @Test
        void handle_shouldLogNothing_whenTheRefusalHasNoErrorLine() {
            var messages = loggedMessagesOf(InboundCredentialCheck.class, () -> postQuietly(settings(null), "X-API-Key", SECRET));

            assertThat(messages).isEmpty();
        }
    }

    @Nested
    class InternalServiceKey {
        private AgentConfig configWithKey(@Nullable String key) {
            return new AgentConfig() {
                @Override
                protected Optional<String> getProperty(String propertyKey, String envVar, boolean isSecret) {
                    return "INTERNAL_SERVICE_API_KEY".equals(envVar)
                            ? Optional.ofNullable(key)
                            : super.getProperty(propertyKey, envVar, isSecret);
                }
            };
        }

        @ParameterizedTest
        @CsvSource(nullValues = "NONE", value = {"NONE", "wrong-key", "s3cr3t-key-suffix", "S3CR3T-KEY"})
        void internalServiceKey_shouldRefuseWith401Unauthorized_whenTheKeyInXApiKeyIsMissingOrWrong(@Nullable String sentKey)
                throws Exception {
            var response = post(internalServiceKey(configWithKey(SECRET), null), sentKey == null ? null : "X-API-Key", sentKey);

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.body()).isEqualTo("{\"detail\":\"Unauthorized\"}");
            assertThat(routeCalls).hasValue(0);
        }

        @Test
        void internalServiceKey_shouldLetTheRequestThrough_whenXApiKeyCarriesTheKey() throws Exception {
            var response = post(internalServiceKey(configWithKey(SECRET), null), "X-API-Key", SECRET);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(routeCalls).hasValue(1);
        }

        @Test
        void internalServiceKey_shouldNotAcceptTheKeyInAnotherHeader() throws Exception {
            var response = post(internalServiceKey(configWithKey(SECRET), null), "Authorization", SECRET);

            assertThat(response.statusCode()).isEqualTo(401);
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "   "})
        void internalServiceKey_shouldLetEveryRequestThrough_whenNoKeyIsConfiguredAndNoRefusalIsGiven(@Nullable String unsetKey)
                throws Exception {
            var response = post(internalServiceKey(configWithKey(unsetKey), null), null, null);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(routeCalls).hasValue(1);
        }

        @Test
        void internalServiceKey_shouldAnswerTheCallersRefusal_whenNoKeyIsConfigured() throws Exception {
            var refusal = new Refusal(SERVICE_UNAVAILABLE, "INTERNAL_SERVICE_API_KEY is not configured.");

            var response = post(internalServiceKey(configWithKey(null), refusal), "X-API-Key", SECRET);

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).isEqualTo("{\"detail\":\"INTERNAL_SERVICE_API_KEY is not configured.\"}");
            assertThat(routeCalls).hasValue(0);
        }
    }

    private HttpResponse<String> postQuietly(Settings settings, @Nullable String header, @Nullable String value) {
        try {
            return post(settings, header, value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            stopServer();
        }
    }

    @Test
    void settingsToString_shouldHideTheSecret() {
        var settings = new Settings("X-API-Key", "", SECRET, null, new Refusal(UNAUTHORIZED, "Unauthorized"));

        assertThat(settings.toString()).doesNotContain(SECRET).contains("secret=***");
    }

    @Test
    void sameSecret_shouldBeTrueOnlyForTheSameCharacters() {
        assertThat(InboundCredentialCheck.sameSecret("s3cr3t-ü", "s3cr3t-ü")).isTrue();
        assertThat(InboundCredentialCheck.sameSecret("s3cr3t-ü", "s3cr3t-u")).isFalse();
        assertThat(InboundCredentialCheck.sameSecret("s3cr3t", "s3cr3t ")).isFalse();
        assertThat(InboundCredentialCheck.sameSecret("s3cr3t", "")).isFalse();
    }

    private HttpResponse<String> post(Settings settings, @Nullable String header, @Nullable String value) throws Exception {
        return post(new InboundCredentialCheck(settings), header, value);
    }

    private HttpResponse<String> post(InboundCredentialCheck check, @Nullable String header, @Nullable String value) throws Exception {
        server = JavalinAppFactory.create(config -> {
            config.routes.before(GUARDED_PATH, check);
            config.routes.post(GUARDED_PATH, context -> {
                routeCalls.incrementAndGet();
                context.result(context.body());
            });
        }).start("localhost", 0);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(server.port(), GUARDED_PATH)))
                .POST(HttpRequest.BodyPublishers.ofString("{}"));
        if (header != null) {
            request.header(header, value);
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
