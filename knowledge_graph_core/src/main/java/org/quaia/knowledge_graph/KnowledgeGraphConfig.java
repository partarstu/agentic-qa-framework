// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import java.nio.file.Path;

/**
 * Settings of the knowledge graph connection and of its embeddings, implemented by the configuration of every agent that uses the graph.
 */
public interface KnowledgeGraphConfig {
    String getVectorDbUrl();

    String getVectorDbToken();

    String getNeo4jUsername();

    String getNeo4jDatabase();

    int getNeo4jMaxConnectionPoolSize();

    int getNeo4jConnectionAcquisitionTimeoutSeconds();

    int getNeo4jConnectionTimeoutSeconds();

    int getNeo4jMaxTransactionRetryTimeSeconds();

    String getKnowledgeEmbeddingModel();

    int getKnowledgeEmbeddingBatchSize();

    /** The folder of the granite-embedding-97m-multilingual-r2 files, which are downloaded into it once when they are missing. */
    Path getKnowledgeEmbeddingModelPath();

    double getTimingEwmaAlpha();

    double getStabilityEwmaAlpha();
}
