// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.google.common.base.CharMatcher;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.orchestrator.OrchestratorConfig;

import java.time.Clock;
import java.time.Duration;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongSupplier;

import static io.javalin.http.Header.AUTHORIZATION;
import static io.javalin.http.Header.WWW_AUTHENTICATE;
import static io.javalin.http.Header.X_FORWARDED_FOR;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNullElse;
import static java.util.function.Predicate.not;
import static org.quaia.core.InboundCredentialCheck.sameSecret;
import static org.quaia.core.utils.IsoTimestamps.isoUtc;

/** The dashboard's login: the configured credentials, the bearer tokens it issues and verifies, and the bound on login attempts. */
@Singleton
public final class DashboardAuth {
    private static final Logger LOG = LoggerFactory.getLogger(DashboardAuth.class);
    private static final int BCRYPT_PASSWORD_BYTES = 72;
    private static final String BEARER_SCHEME = "Bearer";
    private static final String TOKEN_TYPE = "bearer";
    private static final String NOT_AUTHENTICATED = "Not authenticated";
    private static final String INVALID_TOKEN = "Invalid or expired token";

    private final String username;
    private final String passwordHash;
    private final String jwtSecret;
    private final Duration tokenLifetime;
    private final InstantSource clock;
    private final LoginRateLimiter loginLimiter;

    /** What a successful login answers: the bearer token and when it expires. */
    record IssuedToken(@NotNull String accessToken, @NotNull String tokenType, @NotNull String expiresAt) {
        @Override
        public @NotNull String toString() {
            return "IssuedToken[tokenType=%s, expiresAt=%s]".formatted(tokenType, expiresAt);
        }
    }

    @Inject
    DashboardAuth(@NotNull OrchestratorConfig config) {
        this(config, InstantSource.system(), new LoginRateLimiter(config));
    }

    DashboardAuth(@NotNull OrchestratorConfig config, @NotNull InstantSource clock, @NotNull LoginRateLimiter loginLimiter) {
        this.username = config.getDashboardUsername();
        this.passwordHash = config.getDashboardPasswordHash();
        this.jwtSecret = config.getDashboardJwtSecret();
        this.tokenLifetime = config.getDashboardJwtExpiry();
        this.clock = clock;
        this.loginLimiter = loginLimiter;
    }

    /**
     * Refuses a configuration that cannot authenticate a login securely, before the orchestrator starts.
     *
     * @throws IllegalStateException when the user name, the password hash or the token secret is missing, or the hash is no bcrypt hash
     */
    public void validateConfiguration() {
        if (!isConfigured()) {
            throw new IllegalStateException("DASHBOARD_USERNAME, DASHBOARD_PASSWORD_HASH and DASHBOARD_JWT_SECRET are required.");
        }
        try {
            BCrypt.checkpw(new byte[0], passwordHash);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("DASHBOARD_PASSWORD_HASH is not a valid bcrypt hash.", e);
        }
    }

    /**
     * Whether the credentials are the configured ones; never without a complete configuration, the user name compared in constant time
     * and a password beyond bcrypt's 72 bytes rejected only after the same hashing as any other.
     *
     * @throws IllegalArgumentException when either user name is not ASCII, which the constant-time comparison cannot take
     */
    boolean authenticate(@NotNull String submittedUsername, @NotNull String password) {
        if (!isConfigured()) {
            LOG.error("Dashboard authentication is not configured; rejecting login attempt.");
            return false;
        }
        boolean isUsernameCorrect = isEqualInConstantTime(submittedUsername, username);
        var passwordBytes = password.getBytes(UTF_8);
        var hashedPart = Arrays.copyOf(passwordBytes, Math.min(passwordBytes.length, BCRYPT_PASSWORD_BYTES));
        boolean isPasswordCorrect = BCrypt.checkpw(hashedPart, passwordHash) && passwordBytes.length <= BCRYPT_PASSWORD_BYTES;
        return isUsernameCorrect && isPasswordCorrect;
    }

    /**
     * Issues a token for the user that expires after the configured lifetime.
     *
     * @throws HttpFailure with status 503 when the authentication is not configured
     */
    @NotNull IssuedToken createToken(@NotNull String user) {
        if (!isConfigured()) {
            throw new HttpFailure(SERVICE_UNAVAILABLE, "Authentication is not configured.");
        }
        var issuedAt = clock.instant();
        var expiresAt = issuedAt.plus(tokenLifetime);
        var token = JWT.create().withSubject(user).withExpiresAt(expiresAt).withIssuedAt(issuedAt).sign(Algorithm.HMAC256(jwtSecret));
        return new IssuedToken(token, TOKEN_TYPE, isoUtc(expiresAt));
    }

    /** The user of a token signed with the configured secret that is neither expired nor issued in the future. */
    @NotNull Optional<String> verifyToken(@NotNull String token) {
        if (jwtSecret.isEmpty()) {
            LOG.error("DASHBOARD_JWT_SECRET is not configured; rejecting token verification.");
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(verifier().verify(token).getSubject());
        } catch (JWTVerificationException _) {
            return Optional.empty();
        }
    }

    /**
     * The user of the request's bearer token.
     *
     * @throws HttpFailure with status 401 when the request has no bearer token (with the {@code WWW-Authenticate} challenge) or
     *                             its token does not verify
     */
    @NotNull String authenticatedUser(@NotNull Context context) {
        var credentials = bearerCredentials(context.header(AUTHORIZATION));
        if (credentials.isEmpty()) {
            context.header(WWW_AUTHENTICATE, BEARER_SCHEME);
            throw new HttpFailure(UNAUTHORIZED, NOT_AUTHENTICATED);
        }
        return verifyToken(credentials.get()).orElseThrow(() -> new HttpFailure(UNAUTHORIZED, INVALID_TOKEN));
    }

    /** Records a login attempt of the request's client, or gives the whole seconds it has to wait when it used up its attempts. */
    @NotNull OptionalLong loginWait(@NotNull Context context) {
        return loginLimiter.check(loginLimiter.clientOf(context));
    }

    private boolean isConfigured() {
        return !username.isEmpty() && !passwordHash.isEmpty() && !jwtSecret.isEmpty();
    }

    private JWTVerifier verifier() {
        var verification = (JWTVerifier.BaseVerification) JWT.require(Algorithm.HMAC256(jwtSecret));
        return verification.build(Clock.fixed(clock.instant(), ZoneOffset.UTC));
    }

    private static boolean isEqualInConstantTime(String submitted, String configured) {
        if (!CharMatcher.ascii().matchesAllOf(submitted) || !CharMatcher.ascii().matchesAllOf(configured)) {
            throw new IllegalArgumentException("User names are compared in constant time only as ASCII text");
        }
        return sameSecret(submitted, configured);
    }

    private static Optional<String> bearerCredentials(@Nullable String authorization) {
        if (authorization == null || authorization.isEmpty()) {
            return Optional.empty();
        }
        int separator = authorization.indexOf(' ');
        var scheme = separator < 0 ? authorization : authorization.substring(0, separator);
        var credentials = separator < 0 ? "" : authorization.substring(separator + 1).strip();
        return scheme.equalsIgnoreCase(BEARER_SCHEME) ? Optional.of(credentials).filter(not(String::isEmpty)) : Optional.empty();
    }

    /**
     * At most the configured login attempts per client in a sliding window, kept for at most 10,000 clients, the one idle longest
     * evicted first; safe for concurrent use.
     */
    static final class LoginRateLimiter {
        static final int MAX_CLIENTS = 10_000;
        private static final double NANOS_PER_SECOND = 1e9;
        private static final String UNKNOWN_CLIENT = "unknown";

        private final int maxAttempts;
        private final Duration window;
        private final int trustedProxyHops;
        private final int maxClients;
        private final LongSupplier nanoTime;
        // In access order, so that the client idle longest comes first.
        private final LinkedHashMap<String, ArrayDeque<Long>> attemptsByClient = new LinkedHashMap<>(16, 0.75f, true);

        LoginRateLimiter(@NotNull OrchestratorConfig config) {
            this(config, MAX_CLIENTS, System::nanoTime);
        }

        LoginRateLimiter(@NotNull OrchestratorConfig config, int maxClients, @NotNull LongSupplier nanoTime) {
            this.maxAttempts = config.getLoginRateLimitAttempts();
            this.window = config.getLoginRateLimitWindow();
            this.trustedProxyHops = config.getLoginRateLimitTrustedProxyHops();
            this.maxClients = maxClients;
            this.nanoTime = nanoTime;
        }

        /** Records the client's attempt, or gives the whole seconds to wait, at least one, without recording it. */
        synchronized @NotNull OptionalLong check(@NotNull String client) {
            long now = nanoTime.getAsLong();
            var attempts = attemptsByClient.computeIfAbsent(client, _ -> new ArrayDeque<>());
            while (!attempts.isEmpty() && attempts.getFirst() <= now - window.toNanos()) {
                attempts.removeFirst();
            }
            if (attempts.size() >= maxAttempts) {
                double waitSeconds = window.toSeconds() - (now - attempts.getFirst()) / NANOS_PER_SECOND;
                return OptionalLong.of(Math.max(1, (long) waitSeconds));
            }
            attempts.addLast(now);
            var clients = attemptsByClient.keySet().iterator();
            while (attemptsByClient.size() > maxClients) {
                clients.next();
                clients.remove();
            }
            return OptionalLong.empty();
        }

        /**
         * The client a login comes from: with trusted proxy hops configured and at least that many {@code X-Forwarded-For} entries, the
         * entry that many hops from the end, otherwise the connection's peer.
         */
        @NotNull String clientOf(@NotNull Context context) {
            var forwarded = Arrays.stream(requireNonNullElse(context.header(X_FORWARDED_FOR), "").split(","))
                    .map(String::strip)
                    .filter(not(String::isEmpty))
                    .toList();
            if (trustedProxyHops > 0 && forwarded.size() >= trustedProxyHops) {
                return forwarded.get(forwarded.size() - trustedProxyHops);
            }
            return requireNonNullElse(context.req().getRemoteAddr(), UNKNOWN_CLIENT);
        }
    }
}
