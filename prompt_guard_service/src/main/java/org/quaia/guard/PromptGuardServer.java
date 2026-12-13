// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.guard;

import io.javalin.Javalin;
import org.quaia.core.AbstractServer;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.InboundCredentialCheck;
import org.quaia.core.JavalinAppFactory;
import org.quaia.core.dto.PromptGuardCheck;

import static org.quaia.core.InboundCredentialCheck.internalServiceKey;
import static org.quaia.core.JavalinAppFactory.TEXT_REQUEST_MAX_BYTES;
import static org.quaia.core.JavalinAppFactory.guarded;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.core.JavalinAppFactory.serveHealth;

/** The prompt guard service's main class: it answers the health check and the injection check behind the internal-service key. */
@Singleton
public final class PromptGuardServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PromptGuardServer.class);
    private static final String CHECK_PATH = "/check";
    private static final String CHECK_FAILURE = "Error checking for prompt injection";

    private final PromptGuardConfig config;
    private final InboundCredentialCheck apiKeyCheck;
    private final InjectionClassifier classifier;
    // Set once by start(); close() runs on the JVM's shutdown hook thread.
    private volatile @Nullable Javalin app;

    @Inject
    PromptGuardServer(@NotNull PromptGuardConfig config, @NotNull InjectionClassifier classifier) {
        this.config = config;
        this.apiKeyCheck = internalServiceKey(config, null);
        this.classifier = classifier;
    }

    static void main() {
        AbstractServer.launch().get(PromptGuardServer.class).start();
    }

    /** Serves on the configured host and port; the model is not loaded before the first check. */
    public @NotNull Javalin start() {
        var started = JavalinAppFactory.create(this::configure).start(config.getHost(), config.getStartPort());
        app = started;
        LOG.info("Prompt Guard service started on {}:{}", config.getHost(), started.port());
        return started;
    }

    @Override
    public void close() {
        var started = app;
        if (started != null) {
            started.stop();
        }
    }

    private void configure(JavalinConfig javalin) {
        javalin.http.maxRequestSize = TEXT_REQUEST_MAX_BYTES;
        serveHealth(javalin);
        javalin.routes.before(CHECK_PATH, apiKeyCheck);
        javalin.routes.post(CHECK_PATH, guarded(this::check, LOG, CHECK_FAILURE));
    }

    private void check(Context context) {
        var request = requestBody(context, PromptGuardCheck.Request.class);
        var isInjection = classifier.isInjection(request.prompt(), request.promptDescription(), request.threshold());
        context.json(new PromptGuardCheck.Response(isInjection));
    }
}
