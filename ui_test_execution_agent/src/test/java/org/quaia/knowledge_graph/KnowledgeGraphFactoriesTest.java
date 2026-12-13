// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.Driver;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.service.EmbeddingService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeGraphFactoriesTest {

    @Test
    void embeddingModel_shouldExposeTheDocumentModelOfTheEmbeddingService() {
        var embeddingService = mock(EmbeddingService.class);
        var model = mock(EmbeddingModel.class);
        when(embeddingService.getModel()).thenReturn(model);

        assertThat(new KnowledgeGraphCoreFactory().embeddingModel(embeddingService)).isSameAs(model);
    }

    @Test
    void neo4jFactory_shouldCreateTheDriverAndAMigrationStateNotYetSucceeded() {
        var config = mock(UiTestAgentConfig.class);
        when(config.getNeo4jDatabase()).thenReturn("neo4j");
        when(config.getVectorDbUrl()).thenReturn("bolt://localhost:7687");
        when(config.getNeo4jUsername()).thenReturn("neo4j");
        when(config.getVectorDbToken()).thenReturn("secret");
        when(config.getNeo4jMaxConnectionPoolSize()).thenReturn(5);
        when(config.getNeo4jConnectionAcquisitionTimeoutSeconds()).thenReturn(5);
        when(config.getNeo4jConnectionTimeoutSeconds()).thenReturn(5);
        when(config.getNeo4jMaxTransactionRetryTimeSeconds()).thenReturn(5);

        try (var factory = new Neo4jFactory(config)) {
            Driver driver = factory.driver();

            assertThat(driver).isNotNull();
            assertThat(factory.migrationState(driver).isSucceeded()).isFalse();
        }
    }
}
