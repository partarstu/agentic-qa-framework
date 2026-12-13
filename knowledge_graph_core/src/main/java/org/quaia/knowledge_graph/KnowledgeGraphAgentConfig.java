// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/**
 * The configuration of an agent that uses the knowledge graph: the graph's settings, defaulted in {@code knowledge-graph-core.properties}.
 */
public abstract class KnowledgeGraphAgentConfig extends AgentConfig implements KnowledgeGraphConfig {
    private static final String KNOWLEDGE_GRAPH_CONFIG_FILE = "knowledge-graph-core.properties";

    private final ConfigProperty<String> vectorDbUrl;
    private final ConfigProperty<String> vectorDbKey;
    private final ConfigProperty<String> neo4jUsername;
    private final ConfigProperty<String> neo4jDatabase;
    private final ConfigProperty<Integer> neo4jMaxConnectionPoolSize;
    private final ConfigProperty<Integer> neo4jConnectionAcquisitionTimeoutSeconds;
    private final ConfigProperty<Integer> neo4jConnectionTimeoutSeconds;
    private final ConfigProperty<Integer> neo4jMaxTransactionRetryTimeSeconds;
    private final ConfigProperty<String> knowledgeEmbeddingModel;
    private final ConfigProperty<Integer> knowledgeEmbeddingBatchSize;
    private final ConfigProperty<String> knowledgeEmbeddingModelPath;
    private final ConfigProperty<Double> timingEwmaAlpha;
    private final ConfigProperty<Double> stabilityEwmaAlpha;

    protected KnowledgeGraphAgentConfig(@NotNull Function<String, String> environment) {
        super(List.of(KNOWLEDGE_GRAPH_CONFIG_FILE), environment);
        this.vectorDbUrl = getRequiredProperty("vector.db.url", "VECTOR_DB_URL", false);
        this.vectorDbKey = loadPropertyAsString("vector.db.key", "VECTOR_DB_KEY", true);
        this.neo4jUsername = loadPropertyAsString("neo4j.username", "NEO4J_USERNAME", false);
        this.neo4jDatabase = loadPropertyAsString("neo4j.database", "NEO4J_DATABASE", false);
        this.neo4jMaxConnectionPoolSize = loadPropertyAsInteger(
                "neo4j.max.connection.pool.size", "NEO4J_MAX_CONNECTION_POOL_SIZE", false);
        this.neo4jConnectionAcquisitionTimeoutSeconds = loadPropertyAsInteger(
                "neo4j.connection.acquisition.timeout.seconds", "NEO4J_CONNECTION_ACQUISITION_TIMEOUT_SECONDS", false);
        this.neo4jConnectionTimeoutSeconds = loadPropertyAsInteger(
                "neo4j.connection.timeout.seconds", "NEO4J_CONNECTION_TIMEOUT_SECONDS", false);
        this.neo4jMaxTransactionRetryTimeSeconds = loadPropertyAsInteger(
                "neo4j.max.transaction.retry.time.seconds", "NEO4J_MAX_TRANSACTION_RETRY_TIME_SECONDS", false);
        this.knowledgeEmbeddingModel = loadPropertyAsString("knowledge.embedding.model", "KNOWLEDGE_EMBEDDING_MODEL", false);
        this.knowledgeEmbeddingBatchSize = loadPropertyAsInteger(
                "knowledge.embedding.batch.size", "KNOWLEDGE_EMBEDDING_BATCH_SIZE", false);
        this.knowledgeEmbeddingModelPath = loadPropertyAsString("knowledge.embedding.model.path", "KNOWLEDGE_EMBEDDING_MODEL_PATH", false);
        this.timingEwmaAlpha = loadPropertyAsDouble("timing.ewma.alpha", "TIMING_EWMA_ALPHA", false);
        this.stabilityEwmaAlpha = loadPropertyAsDouble("stability.ewma.alpha", "STABILITY_EWMA_ALPHA", false);
    }

    @Override
    public String getVectorDbUrl() {
        return vectorDbUrl.value();
    }

    @Override
    public String getVectorDbToken() {
        return vectorDbKey.value();
    }

    @Override
    public String getNeo4jUsername() {
        return neo4jUsername.value();
    }

    @Override
    public String getNeo4jDatabase() {
        return neo4jDatabase.value();
    }

    @Override
    public int getNeo4jMaxConnectionPoolSize() {
        return neo4jMaxConnectionPoolSize.value();
    }

    @Override
    public int getNeo4jConnectionAcquisitionTimeoutSeconds() {
        return neo4jConnectionAcquisitionTimeoutSeconds.value();
    }

    @Override
    public int getNeo4jConnectionTimeoutSeconds() {
        return neo4jConnectionTimeoutSeconds.value();
    }

    @Override
    public int getNeo4jMaxTransactionRetryTimeSeconds() {
        return neo4jMaxTransactionRetryTimeSeconds.value();
    }

    @Override
    public String getKnowledgeEmbeddingModel() {
        return knowledgeEmbeddingModel.value();
    }

    @Override
    public int getKnowledgeEmbeddingBatchSize() {
        return knowledgeEmbeddingBatchSize.value();
    }

    @Override
    public Path getKnowledgeEmbeddingModelPath() {
        return Path.of(knowledgeEmbeddingModelPath.value());
    }

    @Override
    public double getTimingEwmaAlpha() {
        return timingEwmaAlpha.value();
    }

    @Override
    public double getStabilityEwmaAlpha() {
        return stabilityEwmaAlpha.value();
    }
}
