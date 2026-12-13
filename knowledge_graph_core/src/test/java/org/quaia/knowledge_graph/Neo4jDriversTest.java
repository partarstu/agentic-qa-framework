// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Neo4jDriversTest {

    @Test
    void create_shouldRejectTheConfiguration_whenPasswordIsMissing() {
        assertPasswordRejected(null);
    }

    @Test
    void create_shouldRejectTheConfiguration_whenPasswordIsBlank() {
        assertPasswordRejected("  ");
    }

    @Test
    void create_shouldCreateTheDriverWithoutConnecting_whenTheConfigurationIsComplete() {
        var config = mock(KnowledgeGraphConfig.class);
        when(config.getVectorDbUrl()).thenReturn("bolt://localhost:7687");
        when(config.getNeo4jUsername()).thenReturn("neo4j");
        when(config.getVectorDbToken()).thenReturn("secret");
        when(config.getNeo4jMaxConnectionPoolSize()).thenReturn(5);
        when(config.getNeo4jConnectionAcquisitionTimeoutSeconds()).thenReturn(5);
        when(config.getNeo4jConnectionTimeoutSeconds()).thenReturn(5);
        when(config.getNeo4jMaxTransactionRetryTimeSeconds()).thenReturn(5);

        try (var driver = Neo4jDrivers.create(config)) {
            assertThat(driver).isNotNull();
        }
    }

    private static void assertPasswordRejected(String password) {
        var config = mock(KnowledgeGraphConfig.class);
        when(config.getVectorDbUrl()).thenReturn("bolt://localhost:7687");
        when(config.getNeo4jUsername()).thenReturn("neo4j");
        when(config.getVectorDbToken()).thenReturn(password);

        assertThatThrownBy(() -> Neo4jDrivers.create(config))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("VECTOR_DB_KEY");
    }
}
