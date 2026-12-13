// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.PromptGuardCheck;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;

import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.time.Duration;

import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.InboundCredentialCheck.API_KEY_HEADER;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;

/** The client of the prompt-guard service, which tells whether a text is a prompt injection; it is thread-safe. */
final class PromptGuard {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HttpCallPolicy CALL_POLICY = HttpCallPolicy.noRetries("the prompt-guard service");
    private static final String FAILURE_MESSAGE = "Failed to check prompt injection: %s";

    private final @Nullable String checkUrl;
    private final @Nullable String apiKey;
    private final double threshold;

    PromptGuard(@Nullable String serviceUrl, @Nullable String apiKey, double threshold) {
        this.checkUrl = serviceUrl == null ? null : "%s/check".formatted(serviceUrl.trim());
        this.apiKey = apiKey;
        this.threshold = threshold;
    }

    static @NotNull PromptGuard from(@NotNull AgentConfig config) {
        return new PromptGuard(config.promptGuard().serviceUrl().orElse(null), config.getInternalServiceApiKey().orElse(null),
                config.promptGuard().minScore());
    }

    /**
     * Asks the service whether the text, introduced to it by the description, is a prompt injection.
     *
     * @throws PromptGuardException if no service URL is configured or the service cannot give an answer
     */
    boolean isInjection(@NotNull String text, @NotNull String description) {
        if (checkUrl == null) {
            throw new PromptGuardException("PROMPT_GUARD_SERVICE_URL is not set in configuration");
        }
        try {
            var response = send(checkRequest(checkUrl, text, description), CALL_POLICY);
            return readJson(response.body(), PromptGuardCheck.Response.class).isInjection();
        } catch (HttpCallException e) {
            var reason = switch (e.getCause()) {
                case null -> e.getMessage();
                case InterruptedException _ -> "the check was interrupted";
                case Throwable transportFailure -> transportFailure.getMessage();
            };
            throw new PromptGuardException(FAILURE_MESSAGE.formatted(reason), requireNonNullElse(e.getCause(), e));
        } catch (UncheckedIOException e) {
            throw new PromptGuardException(FAILURE_MESSAGE.formatted(e.getCause().getMessage()), e.getCause());
        }
    }

    private HttpRequest checkRequest(String url, String text, String description) {
        var builder = postJson(request(url, TIMEOUT), new PromptGuardCheck.Request(text, description, threshold));
        if (apiKey != null) {
            builder.header(API_KEY_HEADER, apiKey);
        }
        return builder.build();
    }
}
