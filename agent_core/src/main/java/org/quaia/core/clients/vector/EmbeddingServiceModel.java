// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import dev.langchain4j.data.embedding.Embedding;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.EmbeddingServiceCall;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.core.clients.TextEmbedder;
import org.quaia.core.clients.TextEmbedder.TextEmbeddings;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.quaia.core.InboundCredentialCheck.API_KEY_HEADER;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;

/** The client of the embedding service, which embeds texts with the one model it runs; it is thread-safe. */
public final class EmbeddingServiceModel implements TextEmbedder {
    private static final Logger LOG = LoggerFactory.getLogger(EmbeddingServiceModel.class);
    static final String DOCUMENT_ENDPOINT = "/embed-document-text";
    static final String QUERY_ENDPOINT = "/embed-query-text";
    static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 502, 503, 504);
    private static final long FIRST_RETRY_DELAY_MILLIS = 1_000;
    private static final double BACKOFF_MULTIPLIER = 2;

    private final @Nullable String serviceUrl;
    private final @Nullable String apiKey;
    private final Duration timeout;
    private final int attempts;
    private final int maxBatchSize;
    private final HttpCallPolicy callPolicy;

    public EmbeddingServiceModel(@NotNull AgentConfig config) {
        this.serviceUrl = config.embeddingService().url().orElse(null);
        this.apiKey = config.getInternalServiceApiKey().orElse(null);
        this.timeout = config.embeddingService().timeout();
        this.attempts = config.embeddingService().maxRetries();
        this.maxBatchSize = config.embeddingService().maxBatchSize();
        if (maxBatchSize < 1) {
            throw new IllegalArgumentException("EMBEDDING_MAX_BATCH_SIZE must be at least 1, but is %d".formatted(maxBatchSize));
        }
        var retryPolicy = new RetryPolicy(Math.max(attempts - 1, 0), FIRST_RETRY_DELAY_MILLIS, 0, BACKOFF_MULTIPLIER,
                config.embeddingService().retryBackoffCap().toMillis(), 0);
        this.callPolicy = new HttpCallPolicy("the embedding service", retryPolicy, RETRYABLE_STATUS_CODES, true);
    }

    @Override
    public @NotNull TextEmbeddings embedDocuments(@NotNull List<String> texts) {
        return embedInSlices(texts, DOCUMENT_ENDPOINT);
    }

    @Override
    public @NotNull TextEmbeddings embedQueries(@NotNull List<String> texts) {
        return embedInSlices(texts, QUERY_ENDPOINT);
    }

    // The service reports its model only in an answer, so an empty batch, which needs no call, cannot name one.
    private TextEmbeddings embedInSlices(List<String> texts, String endpoint) {
        if (texts.isEmpty()) {
            throw new IllegalArgumentException("The embedding service needs at least one text to embed");
        }
        var embeddings = new ArrayList<Embedding>(texts.size());
        String model = null;
        for (int start = 0; start < texts.size(); start += maxBatchSize) {
            var slice = embedSlice(texts.subList(start, Math.min(start + maxBatchSize, texts.size())), endpoint);
            if (model != null && !model.equals(slice.model())) {
                throw new IllegalStateException("The embedding service switched models within one request: '%s', then '%s'."
                        .formatted(model, slice.model()));
            }
            model = slice.model();
            embeddings.addAll(slice.embeddings());
        }
        return new TextEmbeddings(embeddings, model);
    }

    private TextEmbeddings embedSlice(List<String> texts, String endpoint) {
        var url = Optional.ofNullable(serviceUrl).orElseThrow(() -> new IllegalStateException("EMBEDDING_SERVICE_URL is not configured."));
        if (attempts < 1) {
            throw new IllegalStateException("The embedding service was not called: %d retries are configured.".formatted(attempts));
        }
        LOG.info("Calling the embedding service {} ({} text(s))...", endpoint, texts.size());
        long startNanos = System.nanoTime();
        var request = request(url + endpoint, timeout);
        if (apiKey != null) {
            request.header(API_KEY_HEADER, apiKey);
        }
        var response = send(postJson(request, new EmbeddingServiceCall.Request(texts)).build(), callPolicy);
        var body = readJson(response.body(), EmbeddingServiceCall.Response.class);
        var embeddings = validated(body, texts.size());
        LOG.info("Embedding service call completed in {} ms", Duration.ofNanos(System.nanoTime() - startNanos).toMillis());
        return new TextEmbeddings(embeddings, body.model());
    }

    private static List<Embedding> validated(EmbeddingServiceCall.Response body, int textCount) {
        if (body.model() == null || body.embeddings() == null || body.embeddings().size() != textCount) {
            throw new IllegalStateException("The embedding service answered without a model or with %s embeddings for %d text(s)"
                    .formatted(body.embeddings() == null ? "no" : body.embeddings().size(), textCount));
        }
        return body.embeddings().stream().map(EmbeddingServiceModel::toEmbedding).toList();
    }

    private static Embedding toEmbedding(EmbeddingServiceCall.Embedding embedding) {
        var dense = embedding.dense();
        if (dense == null || dense.length == 0) {
            throw new IllegalStateException("The embedding service answered with an embedding without a dense vector");
        }
        return Embedding.from(dense);
    }
}
