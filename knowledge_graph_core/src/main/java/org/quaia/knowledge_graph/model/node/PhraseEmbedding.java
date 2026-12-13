// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.model.node;

import org.quaia.knowledge_graph.model.node.IEntity.Embeddable;

import java.util.UUID;

import static java.util.Objects.requireNonNull;

/**
 * Represents a {@code PhraseEmbedding} Neo4j node storing a single phrase (prerequisite or effect)
 * with its pre-computed 384-dimensional semantic embedding as a native vector property.
 */
public record PhraseEmbedding(UUID id, String phrase, float[] embedding, PhraseType type) implements Embeddable {

    public static final String LABEL = "PhraseEmbedding";
    public static final String VECTOR_INDEX = "phrase_embedding_vector_index";
    public static final String PROP_PHRASE = "phrase";
    public static final String PROP_TYPE = "type";

    public enum PhraseType {
        PREREQUISITE, EFFECT, NEGATED_EFFECT
    }

    public PhraseEmbedding {
        requireNonNull(id, "id");
        requireNonNull(phrase, "phrase");
        requireNonNull(type, "type");
        embedding = embedding != null ? embedding.clone() : null;
    }

    public static PhraseEmbedding createPrerequisite(String phrase, float[] embedding) {
        return new PhraseEmbedding(UUID.randomUUID(), phrase, embedding, PhraseType.PREREQUISITE);
    }

    public static PhraseEmbedding createEffect(String phrase, float[] embedding) {
        return new PhraseEmbedding(UUID.randomUUID(), phrase, embedding, PhraseType.EFFECT);
    }

    public static PhraseEmbedding createNegatedEffect(String phrase, float[] embedding) {
        return new PhraseEmbedding(UUID.randomUUID(), phrase, embedding, PhraseType.NEGATED_EFFECT);
    }

    @Override
    public float[] embedding() {
        return embedding != null ? embedding.clone() : null;
    }
}