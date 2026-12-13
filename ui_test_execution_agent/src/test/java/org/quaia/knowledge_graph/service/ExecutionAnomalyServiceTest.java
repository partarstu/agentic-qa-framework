// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly.Kind;
import org.quaia.knowledge_graph.model.node.ExecutionRun.ExecutionMode;
import org.quaia.knowledge_graph.repository.ExecutionAnomalyRepository;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExecutionAnomalyServiceTest {

    @Mock
    private ExecutionAnomalyRepository mockRepository;
    @Mock
    private UiTestAgentConfig mockConfig;

    private ExecutionAnomalyService service;

    @BeforeEach
    void setUp() {
        service = new ExecutionAnomalyService(mockRepository, mockConfig);
    }

    @Test
    void record_shouldPersistTheAnomalyWithTheBoundTestCaseAndCappedDetails() {
        when(mockConfig.isAnomalyRecordingEnabled()).thenReturn(true);
        when(mockConfig.getExecutionMode()).thenReturn(ExecutionMode.UNATTENDED);
        var subjectId = UUID.randomUUID();
        service.bindTestCase("Login test");

        service.record(Kind.STEP_FAILED, subjectId, "x".repeat(600));

        var captor = ArgumentCaptor.forClass(ExecutionAnomaly.class);
        verify(mockRepository).persist(captor.capture());
        assertThat(captor.getValue().kind()).isEqualTo(Kind.STEP_FAILED);
        assertThat(captor.getValue().subjectId()).isEqualTo(subjectId);
        assertThat(captor.getValue().testCaseName()).isEqualTo("Login test");
        assertThat(captor.getValue().details()).hasSize(500);
        assertThat(captor.getValue().mode()).isEqualTo("UNATTENDED");
    }

    @Test
    void record_shouldNotPropagateTheError_whenTheAnomalyCannotBePersisted() {
        when(mockConfig.isAnomalyRecordingEnabled()).thenReturn(true);
        when(mockConfig.getExecutionMode()).thenReturn(ExecutionMode.SUPERVISED);
        doThrow(new DatabaseConnectionException("Neo4j connection failed during complex write query execution",
                new ServiceUnavailableException("down"))).when(mockRepository).persist(any());

        assertThatCode(() -> service.record(Kind.STEP_FAILED, UUID.randomUUID(), "verification failed")).doesNotThrowAnyException();
        verify(mockRepository).persist(any());
    }

    @Test
    void record_shouldPersistNothing_whenRecordingIsDisabled() {
        when(mockConfig.isAnomalyRecordingEnabled()).thenReturn(false);

        service.record(Kind.TIMING_OUTLIER, UUID.randomUUID(), "slow");

        verifyNoInteractions(mockRepository);
    }
}
