// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier.BaseVerification;
import com.auth0.jwt.algorithms.Algorithm;
import io.javalin.http.Context;
import jakarta.servlet.http.HttpServletRequest;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.dashboard.DashboardAuth.LoginRateLimiter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;

import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static java.time.ZoneOffset.UTC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

class DashboardAuthTest {
    // A known fixture: the bcrypt hash of "s3cret".
    private static final String ADMIN_HASH = "$2b$12$qwMLhSWccDA4ebzrXCG2NO1rFd043AaCe/0Stg3GGf2XoqopfeeWC";
    // The smoke stack's hash of "smoke-pass".
    private static final String STACK_HASH = "$2b$12$OZG8i8zm/ulUkJ7mqIBqwekJNMXG5Ia.6rOTr0Oqb/1tPFZs1IWNW";
    // Made by pyca's bcrypt: the hash of 71 times "a", and of 36 times "é", which is 72 bytes.
    private static final String HASH_OF_71_BYTES = "$2b$04$Yh7ZYXdt8u4KdS7sU9TZb.BzmOaBMUJSAC/N8GceHANLZalHnFU8C";
    private static final String HASH_OF_72_BYTES = "$2b$04$fJ7XCeLKO7Y9l521Rz1yauwEMd2TREzsWE9l4Kwct.Lp3bhMmac9a";
    private static final String PASSWORD_OF_72_BYTES = "é".repeat(36);
    private static final String SECRET = "a-secret";
    // Issued by PyJWT with the secret above for "admin": valid until 2099, already expired, without a subject, without an expiry.
    private static final String PYJWT_TOKEN = """
            eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhZG1pbiIsImV4cCI6NDA3MDkwODgwMCwiaWF0IjoxNzY3MjI1NjAwfQ.\
            XJrGNKuLltoUWt9PPZ_jHRTXT3mI_ydH5jDF7Ez_xuA""";
    private static final String EXPIRED_PYJWT_TOKEN = """
            eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhZG1pbiIsImV4cCI6MTc2NzIyNTYwMCwiaWF0IjoxNzM1Njg5NjAwfQ.\
            s28v9TVMTcinJS-ZuCYZdQfRPQ9GDi_2JOiyKjX6Nw0""";
    private static final String PYJWT_TOKEN_WITHOUT_SUBJECT = """
            eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJleHAiOjQwNzA5MDg4MDB9.1XpvV3xnWc-KaBCvc1BaTqKmxb5NqKisvGMHzw2nJ6U""";
    private static final String PYJWT_TOKEN_WITHOUT_EXPIRY = """
            eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhZG1pbiJ9.25UPnIf2q3hVVpCDi8BnWktgKE_kTcCiFqnsdzV3V2k""";
    private static final Instant NOW = Instant.parse("2026-11-17T09:15:02.123456Z");

    private static DashboardAuth auth(Map<String, String> environment, InstantSource clock) {
        var config = new OrchestratorConfig(environment(environment));
        return new DashboardAuth(config, clock, new LoginRateLimiter(config));
    }

    private static DashboardAuth configured(String hash) {
        return auth(Map.of("DASHBOARD_USERNAME", "admin", "DASHBOARD_PASSWORD_HASH", hash, "DASHBOARD_JWT_SECRET", SECRET), () -> NOW);
    }

    private static DashboardAuth configured() {
        return configured(ADMIN_HASH);
    }

    @ParameterizedTest
    @CsvSource({"DASHBOARD_USERNAME", "DASHBOARD_PASSWORD_HASH", "DASHBOARD_JWT_SECRET"})
    void validateConfiguration_shouldRefuseTheStart_whenASettingIsMissing(String missing) {
        var environment = new HashMap<>(Map.of("DASHBOARD_USERNAME", "admin", "DASHBOARD_PASSWORD_HASH", ADMIN_HASH,
                "DASHBOARD_JWT_SECRET", SECRET));
        environment.put(missing, "");

        assertThatThrownBy(() -> auth(environment, () -> NOW).validateConfiguration()).isInstanceOf(IllegalStateException.class)
                .hasMessage("DASHBOARD_USERNAME, DASHBOARD_PASSWORD_HASH and DASHBOARD_JWT_SECRET are required.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-hash", "$2b$12$short", "$2b$32$Yh7ZYXdt8u4KdS7sU9TZb.BzmOaBMUJSAC/N8GceHANLZalHnFU8C",
            "$2c$04$Yh7ZYXdt8u4KdS7sU9TZb.BzmOaBMUJSAC/N8GceHANLZalHnFU8C"})
    void validateConfiguration_shouldRefuseTheStart_whenTheHashIsNoBcryptHash(String hash) {
        assertThatThrownBy(() -> configured(hash).validateConfiguration()).isInstanceOf(IllegalStateException.class)
                .hasMessage("DASHBOARD_PASSWORD_HASH is not a valid bcrypt hash.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"$2b$", "$2a$", "$2x$", "$2y$"})
    void validateConfiguration_shouldAcceptEveryBcryptVersion(String version) {
        assertThatCode(() -> configured(HASH_OF_71_BYTES.replace("$2b$", version)).validateConfiguration()).doesNotThrowAnyException();
    }

    @Test
    void authenticate_shouldAcceptTheConfiguredCredentials_andRejectAWrongPasswordOrUser() {
        var auth = configured();

        assertThat(auth.authenticate("admin", "s3cret")).isTrue();
        assertThat(auth.authenticate("admin", "wrong")).isFalse();
        assertThat(auth.authenticate("other", "s3cret")).isFalse();
    }

    @Test
    void authenticate_shouldAcceptTheStackPassword() {
        assertThat(configured(STACK_HASH).authenticate("admin", "smoke-pass")).isTrue();
    }

    @Test
    void authenticate_shouldRejectEveryLogin_andLogWhy_whenNotConfigured() {
        var auth = auth(Map.of("DASHBOARD_USERNAME", "", "DASHBOARD_PASSWORD_HASH", "", "DASHBOARD_JWT_SECRET", ""), () -> NOW);

        var messages = loggedMessagesOf(DashboardAuth.class, () -> {
            assertThat(auth.authenticate("", "")).isFalse();
            assertThat(auth.authenticate("admin", "admin")).isFalse();
        });

        assertThat(messages).containsExactly("Dashboard authentication is not configured; rejecting login attempt.",
                "Dashboard authentication is not configured; rejecting login attempt.");
    }

    @Test
    void authenticate_shouldAcceptAPasswordOfExactly72Bytes_andRejectALongerOneWithTheSamePrefix() {
        var auth = configured(HASH_OF_72_BYTES);

        assertThat(auth.authenticate("admin", PASSWORD_OF_72_BYTES)).isTrue();
        assertThat(auth.authenticate("admin", "%sx".formatted(PASSWORD_OF_72_BYTES))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"$2a$", "$2y$"})
    void authenticate_shouldReadTheBcryptVersionsThatHashAlike_forAPasswordBeyondAscii(String version) {
        assertThat(configured(HASH_OF_72_BYTES.replace("$2b$", version)).authenticate("admin", PASSWORD_OF_72_BYTES)).isTrue();
    }

    @Test
    void authenticate_shouldFail_whenAUserNameIsNotAscii() {
        assertThatThrownBy(() -> configured().authenticate("ädmin", "s3cret")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void createToken_shouldIssueAnHs256TokenWithTheUserItsExpiryAndItsIssueTime() {
        var token = auth(Map.of("DASHBOARD_USERNAME", "admin", "DASHBOARD_PASSWORD_HASH", ADMIN_HASH, "DASHBOARD_JWT_SECRET", SECRET,
                "DASHBOARD_JWT_EXPIRE_HOURS", "2"), () -> NOW).createToken("admin");

        var verifier = (BaseVerification) JWT.require(Algorithm.HMAC256(SECRET));
        var decoded = verifier.build(Clock.fixed(NOW, UTC)).verify(token.accessToken());
        assertThat(decoded.getAlgorithm()).isEqualTo("HS256");
        assertThat(decoded.getType()).isEqualTo("JWT");
        assertThat(decoded.getSubject()).isEqualTo("admin");
        assertThat(decoded.getIssuedAtAsInstant()).isEqualTo(Instant.parse("2026-11-17T09:15:02Z"));
        assertThat(decoded.getExpiresAtAsInstant()).isEqualTo(Instant.parse("2026-11-17T11:15:02Z"));
        assertThat(token.tokenType()).isEqualTo("bearer");
        assertThat(token.expiresAt()).isEqualTo("2026-11-17T11:15:02.123456+00:00");
        assertThat(token.toString()).doesNotContain(token.accessToken());
    }

    @Test
    void createToken_shouldRefuseWith503_whenNotConfigured() {
        var auth = auth(Map.of("DASHBOARD_USERNAME", "", "DASHBOARD_PASSWORD_HASH", "", "DASHBOARD_JWT_SECRET", ""), () -> NOW);

        assertThatThrownBy(() -> auth.createToken("admin")).isInstanceOfSatisfying(HttpFailure.class, failure -> {
            assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE);
            assertThat(failure).hasMessage("Authentication is not configured.");
        });
    }

    @Test
    void verifyToken_shouldReturnTheUser_ofATokenItIssued() {
        var auth = configured();

        assertThat(auth.verifyToken(auth.createToken("admin").accessToken())).contains("admin");
    }

    @Test
    void verifyToken_shouldReturnTheUser_ofATokenTheDeployedServiceIssued() {
        assertThat(configured().verifyToken(PYJWT_TOKEN)).contains("admin");
        assertThat(configured().verifyToken(PYJWT_TOKEN_WITHOUT_EXPIRY)).contains("admin");
    }

    @Test
    void verifyToken_shouldReject_anExpiredTokenOrOneWithoutAUser() {
        assertThat(configured().verifyToken(EXPIRED_PYJWT_TOKEN)).isEmpty();
        assertThat(configured().verifyToken(PYJWT_TOKEN_WITHOUT_SUBJECT)).isEmpty();
    }

    @Test
    void verifyToken_shouldReject_aTokenOfAnotherSecretAnUnsignedOneAndGarbage() {
        var otherSecret = auth(Map.of("DASHBOARD_USERNAME", "admin", "DASHBOARD_PASSWORD_HASH", ADMIN_HASH,
                "DASHBOARD_JWT_SECRET", "another-secret"), () -> NOW).createToken("admin").accessToken();
        var unsigned = JWT.create().withSubject("admin").sign(Algorithm.none());

        assertThat(configured().verifyToken(otherSecret)).isEmpty();
        assertThat(configured().verifyToken(unsigned)).isEmpty();
        assertThat(configured().verifyToken("not-a-token")).isEmpty();
    }

    @Test
    void verifyToken_shouldReject_aTokenIssuedInTheFuture() {
        var later = auth(Map.of("DASHBOARD_USERNAME", "admin", "DASHBOARD_PASSWORD_HASH", ADMIN_HASH, "DASHBOARD_JWT_SECRET", SECRET),
                () -> NOW.plus(Duration.ofMinutes(1))).createToken("admin").accessToken();

        assertThat(configured().verifyToken(later)).isEmpty();
    }

    @Test
    void verifyToken_shouldRejectEveryToken_andLogWhy_withoutASecret() {
        var token = configured().createToken("admin").accessToken();
        var withoutSecret = auth(Map.of("DASHBOARD_USERNAME", "admin", "DASHBOARD_PASSWORD_HASH", ADMIN_HASH, "DASHBOARD_JWT_SECRET", ""),
                () -> NOW);

        var messages = loggedMessagesOf(DashboardAuth.class, () -> assertThat(withoutSecret.verifyToken(token)).isEmpty());

        assertThat(messages).containsExactly("DASHBOARD_JWT_SECRET is not configured; rejecting token verification.");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"Bearer", "Bearer ", "Bearer    ", "Basic abc", " abc", "Token abc"})
    void authenticatedUser_shouldRefuseWith401AndTheBearerChallenge_whenTheRequestHasNoBearerToken(@Nullable String authorization) {
        var context = mock(Context.class);
        when(context.header("Authorization")).thenReturn(authorization);

        assertThatThrownBy(() -> configured().authenticatedUser(context)).isInstanceOfSatisfying(HttpFailure.class, failure -> {
            assertThat(failure.status()).isEqualTo(UNAUTHORIZED);
            assertThat(failure).hasMessage("Not authenticated");
        });
        verify(context).header("WWW-Authenticate", "Bearer");
    }

    @Test
    void authenticatedUser_shouldRefuseWith401WithoutAChallenge_whenTheTokenDoesNotVerify() {
        var context = mock(Context.class);
        when(context.header("Authorization")).thenReturn("Bearer %s".formatted(EXPIRED_PYJWT_TOKEN));

        assertThatThrownBy(() -> configured().authenticatedUser(context)).isInstanceOfSatisfying(HttpFailure.class, failure -> {
            assertThat(failure.status()).isEqualTo(UNAUTHORIZED);
            assertThat(failure).hasMessage("Invalid or expired token");
        });
        verify(context, never()).header("WWW-Authenticate", "Bearer");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ", "bearer ", "BEARER  "})
    void authenticatedUser_shouldReturnTheTokensUser_forTheSchemeInAnyCase(String scheme) {
        var context = mock(Context.class);
        when(context.header("Authorization")).thenReturn("%s%s ".formatted(scheme, PYJWT_TOKEN));

        assertThat(configured().authenticatedUser(context)).isEqualTo("admin");
    }

    @Test
    void loginWait_shouldCountTheAttemptsOfTheRequestsClient() {
        var auth = auth(Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "1"), () -> NOW);
        var context = contextFrom("10.0.0.1", null);

        assertThat(auth.loginWait(context)).isEmpty();
        assertThat(auth.loginWait(context)).isPresent();
        assertThat(auth.loginWait(contextFrom("10.0.0.2", null))).isEmpty();
    }

    private static Context contextFrom(@Nullable String peer, @Nullable String forwardedFor) {
        var context = mock(Context.class);
        var request = mock(HttpServletRequest.class);
        when(context.req()).thenReturn(request);
        when(request.getRemoteAddr()).thenReturn(peer);
        when(context.header("X-Forwarded-For")).thenReturn(forwardedFor);
        return context;
    }

    @Nested
    class LoginRateLimiterTests {
        private final AtomicLong nanoTime = new AtomicLong(1_000_000_000_000L);

        private LoginRateLimiter limiter(Map<String, String> environment, int maxClients) {
            var settings = new HashMap<>(Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "3", "LOGIN_RATE_LIMIT_WINDOW_SECONDS", "60"));
            settings.putAll(environment);
            return new LoginRateLimiter(new OrchestratorConfig(environment(settings)), maxClients, nanoTime::get);
        }

        private void advance(Duration duration) {
            nanoTime.addAndGet(duration.toNanos());
        }

        @Test
        void check_shouldAllowTheConfiguredAttempts_andRefuseTheNextWithTheWholeSecondsUntilTheOldestLeavesTheWindow() {
            var limiter = limiter(Map.of(), LoginRateLimiter.MAX_CLIENTS);
            limiter.check("client");
            advance(Duration.ofSeconds(10));
            limiter.check("client");
            limiter.check("client");
            advance(Duration.ofMillis(5500));

            assertThat(limiter.check("client")).isEqualTo(OptionalLong.of(44));
        }

        @Test
        void check_shouldNotRecordARefusedAttempt() {
            var limiter = limiter(Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "1"), LoginRateLimiter.MAX_CLIENTS);
            limiter.check("client");
            advance(Duration.ofSeconds(30));
            assertThat(limiter.check("client")).isPresent();
            advance(Duration.ofSeconds(30));

            assertThat(limiter.check("client")).isEmpty();
        }

        @Test
        void check_shouldAllowAgain_onceTheOldestAttemptIsAWholeWindowOld() {
            var limiter = limiter(Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "1"), LoginRateLimiter.MAX_CLIENTS);
            limiter.check("client");
            advance(Duration.ofMillis(59_900));
            assertThat(limiter.check("client")).isEqualTo(OptionalLong.of(1));
            advance(Duration.ofMillis(100));

            assertThat(limiter.check("client")).isEmpty();
        }

        @Test
        void check_shouldEvictTheClientIdleLongest_whenMoreClientsThanTheBoundAreKept() {
            var limiter = limiter(Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "1"), 2);
            limiter.check("first");
            limiter.check("second");
            assertThat(limiter.check("first")).isPresent();
            limiter.check("third");

            assertThat(limiter.check("first")).isPresent();
            assertThat(limiter.check("second")).isEmpty();
        }

        @Test
        void maxClients_shouldBeTenThousand() {
            assertThat(LoginRateLimiter.MAX_CLIENTS).isEqualTo(10_000);
        }

        @Test
        void check_shouldFail_whenNoAttemptIsAllowed() {
            var limiter = limiter(Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "0"), LoginRateLimiter.MAX_CLIENTS);

            assertThatThrownBy(() -> limiter.check("client")).isInstanceOf(RuntimeException.class);
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', nullValues = "NONE", value = {
                "1 | 203.0.113.9, 10.0.0.7 | 10.0.0.7",
                "2 | 203.0.113.9, 10.0.0.7 | 203.0.113.9",
                "2 | 203.0.113.9 , , 10.0.0.7 | 203.0.113.9",
                "3 | 203.0.113.9, 10.0.0.7 | 192.0.2.1",
                "1 | NONE | 192.0.2.1",
                "1 | ' , ' | 192.0.2.1"})
        void clientOf_shouldTakeTheEntryTheTrustedHopsAway_orThePeerWhenThereAreTooFew(int hops, @Nullable String forwardedFor,
                                                                                     String client) {
            var limiter = limiter(Map.of("LOGIN_RATE_LIMIT_TRUSTED_PROXY_HOPS", String.valueOf(hops)), LoginRateLimiter.MAX_CLIENTS);

            assertThat(limiter.clientOf(contextFrom("192.0.2.1", forwardedFor))).isEqualTo(client);
        }

        @Test
        void clientOf_shouldTakeThePeer_withoutTrustedHops_evenWithForwardedEntries() {
            var limiter = limiter(Map.of(), LoginRateLimiter.MAX_CLIENTS);

            assertThat(limiter.clientOf(contextFrom("192.0.2.1", "203.0.113.9"))).isEqualTo("192.0.2.1");
        }

        @Test
        void clientOf_shouldNameAnUnknownClient_withoutAPeerAddress() {
            var limiter = limiter(Map.of(), LoginRateLimiter.MAX_CLIENTS);

            assertThat(limiter.clientOf(contextFrom(null, null))).isEqualTo("unknown");
        }
    }
}
