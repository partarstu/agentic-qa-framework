// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients;

import dev.langchain4j.data.embedding.Embedding;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * Turns texts into embeddings, either as documents to be stored or as queries searching for them, which a model may embed differently.
 * Every batch names the model that produced it, so that vectors of different models are never mixed in one collection.
 */
public interface TextEmbedder {

    /** Embeds the texts as documents, in their order. */
    @NotNull TextEmbeddings embedDocuments(@NotNull List<String> texts);

    /** Embeds the texts as search queries, in their order. */
    @NotNull TextEmbeddings embedQueries(@NotNull List<String> texts);

    default @NotNull List<Embedding> embedBatch(@NotNull List<String> texts) {
        return embedDocuments(texts).embeddings();
    }

    default @NotNull List<Embedding> embedBatchForQuery(@NotNull List<String> texts) {
        return embedQueries(texts).embeddings();
    }

    default @NotNull Embedding embed(@NotNull String text) {
        return embedBatch(List.of(text)).getFirst();
    }

    default @NotNull Embedding embedForQuery(@NotNull String text) {
        return embedBatchForQuery(List.of(text)).getFirst();
    }

    /** The embeddings of a batch of texts, in the order of the texts, with the name of the model that produced them. */
    record TextEmbeddings(@NotNull List<Embedding> embeddings, @NotNull String model) {

        public TextEmbeddings {
            embeddings = List.copyOf(embeddings);
        }
    }
}
