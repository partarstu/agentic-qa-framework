// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding;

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
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.EmbeddingServiceCall;
import org.quaia.core.clients.TextEmbedder.TextEmbeddings;
import org.quaia.embedding.TextEmbeddingModel.TextTooLongException;

import java.util.List;
import java.util.function.Function;

import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static io.javalin.http.HttpStatus.UNPROCESSABLE_CONTENT;
import static org.quaia.core.InboundCredentialCheck.internalServiceKey;
import static org.quaia.core.JavalinAppFactory.TEXT_REQUEST_MAX_BYTES;
import static org.quaia.core.JavalinAppFactory.guarded;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.core.JavalinAppFactory.serveHealth;

/**
 * The embedding service's main class: it embeds document and query texts behind the internal-service key and answers the liveness and
 * readiness checks.
 */
@Singleton
public final class EmbeddingServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(EmbeddingServer.class);
    static final String DOCUMENT_PATH = "/embed-document-text";
    static final String QUERY_PATH = "/embed-query-text";
    private static final String READY_PATH = "/ready";
    private static final String EMBEDDING_FAILURE = "Embedding the texts failed";
    private static final String NOT_READY_DETAIL = "Model not ready";

    private final EmbeddingConfig config;
    private final TextEmbeddingModel model;
    private final InboundCredentialCheck apiKeyCheck;
    // Set once by start(); close() runs on the JVM's shutdown hook thread.
    private volatile @Nullable Javalin app;

    @Inject
    EmbeddingServer(@NotNull EmbeddingConfig config, @NotNull TextEmbeddingModel model) {
        this.config = config;
        this.model = model;
        this.apiKeyCheck = internalServiceKey(config, null);
    }

    private record Readiness(@NotNull String status) {
    }

    static void main() {
        AbstractServer.launch().get(EmbeddingServer.class).start();
    }

    /** Serves on the configured host and port and loads the text model in the background. */
    public @NotNull Javalin start() {
        var started = JavalinAppFactory.create(this::configure).start(config.getHost(), config.getStartPort());
        app = started;
        LOG.info("Embedding service started on {}:{}", config.getHost(), started.port());
        LOG.info("Starting warm-up of the text embedding model.");
        model.startWarmUp();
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
        javalin.routes.get(READY_PATH, this::ready);
        javalin.routes.before(DOCUMENT_PATH, apiKeyCheck);
        javalin.routes.before(QUERY_PATH, apiKeyCheck);
        javalin.routes.post(DOCUMENT_PATH, guarded(context -> embed(context, model::embedDocuments), LOG, EMBEDDING_FAILURE));
        javalin.routes.post(QUERY_PATH, guarded(context -> embed(context, model::embedQueries), LOG, EMBEDDING_FAILURE));
    }

    private void ready(Context context) {
        if (!isTextModelLoaded()) {
            throw new HttpFailure(SERVICE_UNAVAILABLE, NOT_READY_DETAIL);
        }
        context.json(new Readiness("ready"));
    }

    private boolean isTextModelLoaded() {
        try {
            model.awaitLoaded();
            return true;
        } catch (RuntimeException failure) {
            LOG.error("The text embedding model failed to load.", failure);
            return false;
        }
    }

    private void embed(Context context, Function<List<String>, TextEmbeddings> embedder) {
        var texts = requestBody(context, EmbeddingServiceCall.Request.class).texts();
        checkLimits(texts);
        var embedded = embedWithinTheTokenBudget(embedder, texts);
        var embeddings = embedded.embeddings().stream().map(embedding -> new EmbeddingServiceCall.Embedding(embedding.vector())).toList();
        context.json(new EmbeddingServiceCall.Response(embeddings, embedded.model()));
    }

    private static TextEmbeddings embedWithinTheTokenBudget(Function<List<String>, TextEmbeddings> embedder, List<String> texts) {
        try {
            return embedder.apply(texts);
        } catch (TextTooLongException tooLong) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, tooLong.getMessage());
        }
    }

    private void checkLimits(List<String> texts) {
        var maxBatchSize = config.embeddingService().maxBatchSize();
        if (texts.size() > maxBatchSize) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, "Batch of %d exceeds the limit of %d texts."
                    .formatted(texts.size(), maxBatchSize));
        }
        var maxLength = config.getMaxTextLength();
        for (int index = 0; index < texts.size(); index++) {
            var text = texts.get(index);
            var length = text.codePointCount(0, text.length());
            if (length > maxLength) {
                throw new HttpFailure(UNPROCESSABLE_CONTENT, "Text at index %d is %d characters long, exceeding the limit of %d."
                        .formatted(index, length, maxLength));
            }
        }
    }
}
