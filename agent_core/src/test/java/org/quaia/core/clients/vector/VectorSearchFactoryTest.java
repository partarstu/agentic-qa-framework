// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.EmbeddingServiceSettings;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;
import org.quaia.core.integration.EmbeddingServiceDouble;
import org.quaia.core.integration.QdrantDouble;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.integration.EmbeddingServiceDouble.DOCUMENT_ENDPOINT;

class VectorSearchFactoryTest {
    private static final String COLLECTION = "jira_issues";

    private final QdrantDouble qdrant = new QdrantDouble();
    private final EmbeddingServiceDouble embedding = new EmbeddingServiceDouble();

    @AfterEach
    void stop() {
        qdrant.close();
        embedding.close();
    }

    @Test
    void vectorIndex_shouldUpsertInBatchesOfTheConfiguredUpsertBatchSize() {
        var records = List.of(record(1, "first"), record(2, "second"), record(3, "third"));

        new VectorSearchFactory().vectorIndex(configWithUpsertBatchSize(2)).upsert(COLLECTION, records);

        assertThat(embedding.embeddingCalls(DOCUMENT_ENDPOINT)).endsWith(List.of("first", "second"), List.of("third"));
        assertThat(qdrant.points(COLLECTION)).hasSize(3);
    }

    private static IndexedRecord record(int id, String text) {
        return new IndexedRecord(PointId.of(id), text, Map.of("key", text));
    }

    private AgentConfig configWithUpsertBatchSize(int upsertBatchSize) {
        var config = mock(AgentConfig.class);
        when(config.qdrant()).thenReturn(new QdrantSettings(qdrant.baseUrl(),
                Optional.empty(),
                Duration.ofSeconds(5),
                COLLECTION,
                "rag_metadata",
                "confluence_documents",
                "sharepoint_documents",
                "test_cases",
                upsertBatchSize));
        when(config.embeddingService()).thenReturn(new EmbeddingServiceSettings(Optional.of(embedding.baseUrl()),
                Duration.ofSeconds(5),
                1,
                Duration.ofSeconds(1),
                32));
        when(config.getInternalServiceApiKey()).thenReturn(Optional.empty());
        return config;
    }
}
