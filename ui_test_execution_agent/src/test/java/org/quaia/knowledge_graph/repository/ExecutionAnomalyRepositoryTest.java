// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.neo4j.driver.Result;
import org.neo4j.driver.TransactionContext;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly.Kind;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExecutionAnomalyRepositoryTest {

    @Mock
    private Neo4jRepositorySupport mockRepositorySupport;
    @Mock
    private UiTestAgentConfig mockConfig;
    @Mock
    private TransactionContext mockTx;

    private ExecutionAnomalyRepository repository;

    @BeforeEach
    void setUp() {
        when(mockRepositorySupport.cypher(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        repository = new ExecutionAnomalyRepository(mockRepositorySupport, mockConfig);
    }

    @Test
    void persist_shouldLinkTheAnomalyToItsSubjectAndTrimTheSubjectHistory() {
        when(mockConfig.getAnomalyHistorySize()).thenReturn(20);
        when(mockTx.run(anyString(), anyMap())).thenReturn(mock(Result.class));
        doAnswer(invocation -> {
            invocation.<Consumer<TransactionContext>>getArgument(0).accept(mockTx);
            return null;
        }).when(mockRepositorySupport).executeComplexWriteQuery(ArgumentMatchers.<Consumer<TransactionContext>>any());
        var subjectId = UUID.randomUUID();
        var anomaly = new ExecutionAnomaly(UUID.randomUUID(), Kind.ELEMENT_LOCATION_FAILED, subjectId, Instant.now(), "Login test",
                "Element not located after 900 ms", "UNATTENDED");

        repository.persist(anomaly);

        var queryCaptor = ArgumentCaptor.forClass(String.class);
        var paramsCaptor = ArgumentCaptor.<Map<String, Object>>captor();
        verify(mockTx, times(2)).run(queryCaptor.capture(), paramsCaptor.capture());
        assertThat(queryCaptor.getAllValues().getFirst()).contains("MATCH (s:UiElement {${PROP_ID}: $subjectId})")
                .contains("-[:${REL_OBSERVED_ON}]->(s)");
        assertThat(paramsCaptor.getAllValues().getFirst())
                .containsEntry("kind", "ELEMENT_LOCATION_FAILED")
                .containsEntry("subjectId", subjectId.toString())
                .containsEntry("testCaseName", "Login test");
        assertThat(queryCaptor.getAllValues().getLast()).contains("UNWIND anomalies[$keep..] AS expired");
        assertThat(paramsCaptor.getAllValues().getLast()).containsEntry("keep", 20);
    }

    @Test
    void persist_shouldMatchAProcedureSubject_whenTheAnomalyIsAboutAStep() {
        doAnswer(invocation -> {
            invocation.<Consumer<TransactionContext>>getArgument(0).accept(mockTx);
            return null;
        }).when(mockRepositorySupport).executeComplexWriteQuery(ArgumentMatchers.<Consumer<TransactionContext>>any());
        when(mockTx.run(anyString(), anyMap())).thenReturn(mock(Result.class));
        var anomaly = new ExecutionAnomaly(UUID.randomUUID(), Kind.STEP_FAILED, UUID.randomUUID(), Instant.now(), null, "failed",
                "SUPERVISED");

        repository.persist(anomaly);

        verify(mockTx).run(argThat((String query) -> query.contains("MATCH (s:Procedure {${PROP_ID}: $subjectId})")), anyMap());
    }
}
