// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.Optional;

/** The address, timeouts and retries of the embedding service and the most texts one embedding request carries. */
public record EmbeddingServiceSettings(@NotNull Optional<String> url, @NotNull Duration timeout, int maxRetries,
                                       @NotNull Duration retryBackoffCap, int maxBatchSize) {

    public static @NotNull EmbeddingServiceSettings load(@NotNull ConfigSource source) {
        return new EmbeddingServiceSettings(
                ConfigSource.nonBlank(source.loadPropertyAsString("embedding.service.url", "EMBEDDING_SERVICE_URL", false)),
                ConfigSource.secondsToDuration(source.loadPropertyAsDouble(
                        "embedding.service.timeout.seconds", "EMBEDDING_SERVICE_TIMEOUT_SECONDS", false).value()),
                source.loadPropertyAsInteger("embedding.service.max.retries", "EMBEDDING_SERVICE_MAX_RETRIES", false).value(),
                ConfigSource.secondsToDuration(source.loadPropertyAsDouble(
                        "embedding.service.retry.backoff.cap.seconds", "EMBEDDING_SERVICE_RETRY_BACKOFF_CAP_SECONDS", false).value()),
                source.loadPropertyAsInteger("embedding.max.batch.size", "EMBEDDING_MAX_BATCH_SIZE", false).value());
    }
}
