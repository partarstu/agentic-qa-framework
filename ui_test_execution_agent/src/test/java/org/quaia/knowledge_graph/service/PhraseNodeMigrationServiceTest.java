// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;
import org.quaia.knowledge_graph.repository.PhraseEmbeddingRepository;
import org.quaia.knowledge_graph.repository.ProcedureRepository;
import org.quaia.knowledge_graph.repository.ProcedureRepository.ProcedureWithPhraseMismatch;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PhraseNodeMigrationServiceTest {

    @Mock
    private ProcedureRepository mockProcedureRepository;
    @Mock
    private PhraseEmbeddingRepository mockPhraseEmbeddingRepository;
    @Mock
    private KnowledgeIngestionService mockKnowledgeIngestionService;

    private PhraseNodeMigrationService service;

    @BeforeEach
    void setUp() {
        service = new PhraseNodeMigrationService(mockProcedureRepository, mockPhraseEmbeddingRepository, mockKnowledgeIngestionService);
    }

    @Test
    @DisplayName("migrateMissingPhraseNodes throws IllegalStateException when forwardMigration fails for a procedure")
    void migrateMissingPhraseNodes_throwsIllegalStateException_whenForwardMigrationFails() {
        Procedure proc = Procedure.createAtomic("proc", List.of(), "", List.of(), List.of(), false);
        when(mockProcedureRepository.findWithMissingPhraseNodes()).thenReturn(List.of(proc));
        doThrow(new RuntimeException("embedding failure")).when(mockKnowledgeIngestionService).createAndSavePhraseNodes(proc);

        assertThatThrownBy(() -> service.migrateMissingPhraseNodes())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("1 procedure(s)");
    }

    @Test
    @DisplayName("migrateMissingPhraseNodes continues with the remaining procedures when backwardRepair fails for one")
    void migrateMissingPhraseNodes_continuesWithRemainingProcedures_whenBackwardRepairFailsForOne() {
        Procedure failing = Procedure.createAtomic("failing", List.of(), "", List.of(), List.of(), false);
        Procedure healthy = Procedure.createAtomic("healthy", List.of(), "", List.of(), List.of(), false);
        var failingMismatch = new ProcedureWithPhraseMismatch(failing, List.of("prereq"), List.of("effect"), List.of());
        var healthyMismatch = new ProcedureWithPhraseMismatch(healthy, List.of("prereq"), List.of("effect"), List.of("negated"));
        when(mockProcedureRepository.findWithMissingPhraseNodes()).thenReturn(List.of());
        when(mockProcedureRepository.findWithPhrasePropertyMismatches()).thenReturn(List.of(failingMismatch, healthyMismatch));
        doThrow(new RuntimeException("db failure")).when(mockProcedureRepository)
                .updatePhraseProperties(eq(failing.id()), any(), any(), any());

        assertThatCode(() -> service.migrateMissingPhraseNodes()).doesNotThrowAnyException();

        verify(mockProcedureRepository).updatePhraseProperties(healthy.id(), List.of("prereq"), List.of("effect"), List.of("negated"));
    }

    @Test
    void migrateMissingPhraseNodes_shouldSkipTheMigrationWithoutThrowing_whenNeo4jIsUnreachable() {
        when(mockProcedureRepository.findWithMissingPhraseNodes())
                .thenThrow(new DatabaseConnectionException("unreachable", new RuntimeException()));

        assertThatCode(() -> service.migrateMissingPhraseNodes()).doesNotThrowAnyException();

        verify(mockProcedureRepository, never()).findWithPhrasePropertyMismatches();
    }
}
