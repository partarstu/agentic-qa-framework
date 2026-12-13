// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.neo4j.driver.Record;
import org.neo4j.driver.Value;
import org.neo4j.driver.Values;
import org.quaia.knowledge_graph.repository.EmbeddingModelIdentity.EmbeddingModelMismatchException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EmbeddingModelIdentityTest {
    private static final String READ = "MATCH (sv:${LABEL_SCHEMA_VERSION}) RETURN sv.embeddingModel AS model";
    private static final String GRANITE = "granite-embedding-97m-multilingual-r2";

    @Mock
    private Neo4jRepositorySupport repositorySupport;

    private EmbeddingModelIdentity identity;

    @BeforeEach
    void setUp() {
        lenient().when(repositorySupport.cypher(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        identity = new EmbeddingModelIdentity(repositorySupport);
    }

    @Test
    void recorded_shouldGiveTheModelOfTheSchemaVersionNode() {
        var record = recordOf(Values.value(GRANITE));
        when(repositorySupport.executeSingleReadQuery(READ)).thenReturn(List.of(record));

        assertThat(identity.recorded()).contains(GRANITE);
    }

    @Test
    void recorded_shouldBeEmpty_whenTheNodeHasNoModel() {
        var record = recordOf(Values.NULL);
        when(repositorySupport.executeSingleReadQuery(READ)).thenReturn(List.of(record));

        assertThat(identity.recorded()).isEmpty();
    }

    @Test
    void recorded_shouldBeEmpty_whenTheGraphHasNoSchemaVersionNode() {
        when(repositorySupport.executeSingleReadQuery(READ)).thenReturn(List.of());

        assertThat(identity.recorded()).isEmpty();
    }

    @Test
    void record_shouldSetTheModelOnTheSchemaVersionNode() {
        identity.record(GRANITE);

        verify(repositorySupport).executeSingleWriteQuery("MATCH (sv:${LABEL_SCHEMA_VERSION}) SET sv.embeddingModel = $model",
                Map.of("model", GRANITE));
    }

    @Test
    void ensureEmbeddedWith_shouldPassAndReadOnlyOnce_whenTheGraphIsEmbeddedWithTheModel() {
        var record = recordOf(Values.value(GRANITE));
        when(repositorySupport.executeSingleReadQuery(READ)).thenReturn(List.of(record));

        identity.ensureEmbeddedWith(GRANITE);
        identity.ensureEmbeddedWith(GRANITE);

        verify(repositorySupport, times(1)).executeSingleReadQuery(READ);
    }

    @Test
    void ensureEmbeddedWith_shouldRefuseAndCheckAgainLater_whenTheGraphIsEmbeddedWithAnotherModel() {
        var otherModel = recordOf(Values.value("bge-small-en-v15"));
        var granite = recordOf(Values.value(GRANITE));
        when(repositorySupport.executeSingleReadQuery(READ)).thenReturn(List.of(otherModel), List.of(granite));

        assertThatThrownBy(() -> identity.ensureEmbeddedWith(GRANITE))
                .isInstanceOf(EmbeddingModelMismatchException.class)
                .hasMessage("The knowledge graph is embedded with %s, this agent uses %s; the UI agent re-embeds the graph at its next start"
                        .formatted("bge-small-en-v15", GRANITE));
        identity.ensureEmbeddedWith(GRANITE);
        verify(repositorySupport, times(2)).executeSingleReadQuery(READ);
    }

    @Test
    void ensureEmbeddedWith_shouldRefuse_whenNoModelIsRecorded() {
        var record = recordOf(Values.NULL);
        when(repositorySupport.executeSingleReadQuery(READ)).thenReturn(List.of(record));

        assertThatThrownBy(() -> identity.ensureEmbeddedWith(GRANITE))
                .isInstanceOf(EmbeddingModelMismatchException.class)
                .hasMessageStartingWith("The knowledge graph is embedded with an unrecorded model, this agent uses %s".formatted(GRANITE));
    }

    private static Record recordOf(Value model) {
        var record = mock(Record.class);
        when(record.get("model")).thenReturn(model);
        return record;
    }
}
