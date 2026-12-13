// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpResponseException;
import io.javalin.http.HttpStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.ErrorBody;

import java.security.MessageDigest;
import java.util.Map;

import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * A before-handler that lets a request through only when a header carries the configured secret, compared in constant time.
 * Registered before a route, it refuses a request before the route reads its body.
 */
public final class InboundCredentialCheck implements Handler {
    private static final Logger LOG = LoggerFactory.getLogger(InboundCredentialCheck.class);
    /** The header that carries the key of the internal services and of the orchestrator's API. */
    public static final String API_KEY_HEADER = "X-API-Key";
    private static final String UNAUTHORIZED_DETAIL = "Unauthorized";

    private final Settings settings;

    public InboundCredentialCheck(@NotNull Settings settings) {
        this.settings = settings;
    }

    /**
     * The check of the internal-service key ({@code INTERNAL_SERVICE_API_KEY}) in {@code X-API-Key}, which refuses a missing or wrong
     * key with 401 {@code {"detail": "Unauthorized"}}.
     *
     * @param whenKeyUnset the answer to every request while no key is configured, or {@code null} to let them through
     */
    public static @NotNull InboundCredentialCheck internalServiceKey(@NotNull AgentConfig config, @Nullable Refusal whenKeyUnset) {
        return new InboundCredentialCheck(new Settings(API_KEY_HEADER, "", config.getInternalServiceApiKey().orElse(null), whenKeyUnset,
                new Refusal(UNAUTHORIZED, UNAUTHORIZED_DETAIL)));
    }

    /**
     * What the check reads and how it answers a request it refuses.
     *
     * @param headerName      the header that carries the credential
     * @param scheme          the text before the secret in the header, e.g. {@code "Bearer "}, or empty for a bare secret
     * @param secret          the expected secret, or {@code null} while none is configured
     * @param whenSecretUnset the answer to every request while no secret is configured, or {@code null} to let them through
     * @param whenRejected    the answer to a request whose credential is missing or wrong
     */
    public record Settings(@NotNull String headerName, @NotNull String scheme, @Nullable String secret, @Nullable Refusal whenSecretUnset,
                           @NotNull Refusal whenRejected) {
        @Override
        public @NotNull String toString() {
            return "Settings[headerName=%s, scheme=%s, secret=%s, whenSecretUnset=%s, whenRejected=%s]".formatted(headerName, scheme,
                    secret == null ? "unset" : "***", whenSecretUnset, whenRejected);
        }
    }

    /**
     * The answer to a refused request: Javalin's own answer for the status without a detail, else the JSON {@code {"detail": ...}}.
     *
     * @param errorLog the line logged at ERROR on each refusal, or {@code null} for none
     */
    public record Refusal(@NotNull HttpStatus status, @Nullable String detail, @Nullable String errorLog) {
        public Refusal(@NotNull HttpStatus status, @Nullable String detail) {
            this(status, detail, null);
        }
    }

    @Override
    public void handle(@NotNull Context context) {
        var secret = settings.secret();
        if (secret == null) {
            if (settings.whenSecretUnset() != null) {
                refuse(context, settings.whenSecretUnset());
            }
            return;
        }
        if (!carriesSecret(context.header(settings.headerName()), secret)) {
            refuse(context, settings.whenRejected());
        }
    }

    private boolean carriesSecret(@Nullable String header, String secret) {
        if (header == null || !header.startsWith(settings.scheme())) {
            return false;
        }
        return sameSecret(secret, header.substring(settings.scheme().length()));
    }

    /** Whether the provided secret equals the expected one, compared in constant time over their UTF-8 bytes. */
    public static boolean sameSecret(@NotNull String expected, @NotNull String provided) {
        return MessageDigest.isEqual(expected.getBytes(UTF_8), provided.getBytes(UTF_8));
    }

    private static void refuse(Context context, Refusal refusal) {
        if (refusal.errorLog() != null) {
            LOG.error(refusal.errorLog());
        }
        if (refusal.detail() == null) {
            throw new HttpResponseException(refusal.status(), refusal.status().getMessage(), Map.of());
        }
        context.status(refusal.status()).json(new ErrorBody(refusal.detail()));
        context.skipRemainingHandlers();
    }
}
