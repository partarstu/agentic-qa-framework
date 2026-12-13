// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/** A call of the embedding service's embed routes: the request the agents and the sync job send and the answer the service gives. */
public final class EmbeddingServiceCall {
    private EmbeddingServiceCall() {
    }

    /**
     * The texts to embed, in their order; an empty text is a valid one.
     *
     * @throws IllegalArgumentException when the list is missing or empty, or holds a {@code null}
     */
    public record Request(@NotNull List<String> texts) {
        public Request {
            if (texts == null) {
                throw new IllegalArgumentException("texts is required");
            }
            if (texts.isEmpty()) {
                throw new IllegalArgumentException("texts must hold at least one text");
            }
            if (texts.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("texts must not hold a null");
            }
            texts = List.copyOf(texts);
        }
    }

    /** One embedding per requested text, in the texts' order, with the name of the model that produced them; the client checks both. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Response(@Nullable List<Embedding> embeddings, @Nullable String model) {
    }

    /** The dense vector of one text. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Embedding(float @Nullable [] dense) {
    }
}
