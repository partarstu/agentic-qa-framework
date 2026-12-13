// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.repository;

import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The embedding model that produced the knowledge graph's vectors, recorded on its {@code SchemaVersion} node, since vectors of
 * different models must never be compared. Thread-safe.
 */
@Singleton
public class EmbeddingModelIdentity {
    static final String PROP_EMBEDDING_MODEL = "embeddingModel";
    private static final Logger LOG = LoggerFactory.getLogger(EmbeddingModelIdentity.class);

    private final Neo4jRepositorySupport repositorySupport;
    private final String readCypher;
    private final String recordCypher;
    private final AtomicBoolean verified = new AtomicBoolean(false);

    public EmbeddingModelIdentity(@NotNull Neo4jRepositorySupport repositorySupport) {
        this.repositorySupport = repositorySupport;
        this.readCypher = repositorySupport.cypher(
                "MATCH (sv:${LABEL_SCHEMA_VERSION}) RETURN sv.%s AS model".formatted(PROP_EMBEDDING_MODEL));
        this.recordCypher = repositorySupport.cypher(
                "MATCH (sv:${LABEL_SCHEMA_VERSION}) SET sv.%s = $model".formatted(PROP_EMBEDDING_MODEL));
    }

    /** The recorded model, empty when the graph's vectors were never attributed to one. */
    public @NotNull Optional<String> recorded() {
        var records = repositorySupport.executeSingleReadQuery(readCypher);
        if (records.isEmpty() || records.getFirst().get("model").isNull()) {
            return Optional.empty();
        }
        return Optional.of(records.getFirst().get("model").asString());
    }

    public void record(@NotNull String model) {
        repositorySupport.executeSingleWriteQuery(recordCypher, Map.of("model", model));
        LOG.info("Recorded the embedding model of the knowledge graph: {}", model);
    }

    /**
     * Returns when the graph's vectors come from the given model, which is then trusted without another read.
     *
     * @throws EmbeddingModelMismatchException while the graph is embedded with another model or none is recorded
     */
    public void ensureEmbeddedWith(@NotNull String model) {
        if (verified.get()) {
            return;
        }
        var recordedModel = recorded().orElse("an unrecorded model");
        if (!recordedModel.equals(model)) {
            throw new EmbeddingModelMismatchException("""
                    The knowledge graph is embedded with %s, this agent uses %s; the UI agent re-embeds the graph at its next start"""
                    .formatted(recordedModel, model));
        }
        verified.set(true);
        LOG.info("Knowledge graph embedding model {} verified", model);
    }

    /** Thrown while the graph's vectors come from another model than the reader's, so that a search would compare incompatible vectors. */
    public static final class EmbeddingModelMismatchException extends IllegalStateException {
        public EmbeddingModelMismatchException(String message) {
            super(message);
        }
    }
}
