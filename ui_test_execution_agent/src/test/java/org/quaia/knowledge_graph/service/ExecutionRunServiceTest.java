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
import org.quaia.UiTestAgentConfig;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.knowledge_graph.execution.ExecutionItem.PreconditionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.TestStepItem;
import org.quaia.knowledge_graph.model.node.ExecutionRun;
import org.quaia.knowledge_graph.model.node.ExecutionRun.ExecutionMode;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.StepResolution.MatchConfidence;
import org.quaia.knowledge_graph.model.node.StepResolution.Outcome;
import org.quaia.knowledge_graph.model.node.StepResolution.Source;
import org.quaia.knowledge_graph.repository.ExecutionRunRepository;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;
import org.quaia.knowledge_graph.service.KnowledgeService.MatchResult;
import org.quaia.knowledge_graph.service.KnowledgeService.ScoredProcedure;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.PRECONDITION;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.TEST_STEP;

@ExtendWith(MockitoExtension.class)
class ExecutionRunServiceTest {
    @Mock
    private ExecutionRunRepository repository;
    @Mock
    private AsyncExecutionPersistenceService persistence;
    @Mock
    private UiTestAgentConfig config;

    private ExecutionRunService service;

    @BeforeEach
    void setUp() {
        service = new ExecutionRunService(repository, persistence, config);
    }

    @Test
    void start_shouldCreateTheRunThroughTheExecutionPersistence() {
        runPersistedWritesAtOnce();
        when(config.getExecutionMode()).thenReturn(ExecutionMode.UNATTENDED);

        service.start("Checkout");

        var run = ArgumentCaptor.forClass(ExecutionRun.class);
        verify(repository).createRun(run.capture());
        assertThat(run.getValue().testCaseName()).isEqualTo("Checkout");
        assertThat(run.getValue().mode()).isEqualTo(ExecutionMode.UNATTENDED);
        verify(persistence).persistRunHistory(any(), anyString());
    }

    @Test
    void recordResolution_shouldKeepTheCandidatesWithTheirScores_andAppendInSequence() {
        runPersistedWritesAtOnce();
        when(config.getExecutionMode()).thenReturn(ExecutionMode.SUPERVISED);
        service.start("Checkout");
        var procedure = Procedure.createAtomic("Click Save", List.of(), "", List.of(), List.of(), false);
        var match = new MatchResult(procedure, MatchConfidence.LOW,
                List.of(new ScoredProcedure(procedure, 1, 2, 0.83, 1, true, List.of("Form open"))), true, true, true);
        var step = new TestStepItem(new TestStep("Save the form", List.of(), "Saved"));

        var first = service.recordResolution(step, Source.OPERATOR_SELECTED, match, procedure.id(), Outcome.SUCCEEDED, 1200);
        var precondition = new PreconditionItem(new Precondition("Open the form", List.of()));
        var second = service.recordResolution(precondition, Source.UNRESOLVED, null, null, Outcome.FAILED, 30);

        assertThat(first.sequence()).isZero();
        assertThat(first.itemType()).isEqualTo(TEST_STEP);
        assertThat(first.confidence()).isEqualTo(MatchConfidence.LOW);
        assertThat(first.wasDemoted()).isTrue();
        assertThat(first.candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.semanticScore()).isEqualTo(0.83);
            assertThat(candidate.satisfiedPrerequisites()).isEqualTo(1);
            assertThat(candidate.totalPrerequisites()).isEqualTo(2);
            assertThat(candidate.sharedParentCount()).isEqualTo(1);
            assertThat(candidate.lowStability()).isTrue();
            assertThat(candidate.unmetPrerequisites()).containsExactly("Form open");
        });
        assertThat(second.sequence()).isEqualTo(1);
        assertThat(second.itemType()).isEqualTo(PRECONDITION);
        assertThat(second.candidates()).isEmpty();
        assertThat(second.confidence()).isNull();
        verify(repository).appendResolution(any(), eq(first));
        verify(repository).appendResolution(any(), eq(second));
    }

    @Test
    void recordResolution_shouldStillAnswerTheResolution_butStoreNothing_whenNoRunWasStarted() {
        var precondition = new PreconditionItem(new Precondition("Open the form", List.of()));
        var resolution = service.recordResolution(precondition, Source.KNOWLEDGE, null, null,
                Outcome.NOT_EXECUTED, 0);

        assertThat(resolution.outcome()).isEqualTo(Outcome.NOT_EXECUTED);
        verifyNoInteractions(persistence, repository);
    }

    @Test
    void start_shouldNotFailTheRun_whenTheGraphIsUnreachable() {
        runPersistedWritesAtOnce();
        when(config.getExecutionMode()).thenReturn(ExecutionMode.SUPERVISED);
        doThrow(new DatabaseConnectionException("down", new RuntimeException())).when(repository).createRun(any());

        assertThatCode(() -> service.start("Checkout")).doesNotThrowAnyException();
    }

    @Test
    void finish_shouldWriteSynchronously_evenOnAnInterruptedThread_andRestoreTheInterrupt() {
        when(config.getExecutionMode()).thenReturn(ExecutionMode.UNATTENDED);
        service.start("Checkout");
        var interruptedDuringWrite = new boolean[1];
        doAnswer(_ -> {
            interruptedDuringWrite[0] = Thread.currentThread().isInterrupted();
            return null;
        }).when(repository).finishRun(any(), any(), eq(ExecutionRun.Status.ABORTED));

        Thread.currentThread().interrupt();
        try {
            service.finish(ExecutionRun.Status.ABORTED);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }

        assertThat(interruptedDuringWrite[0]).isFalse();
        verify(persistence, never()).persistRunHistory(any(), eq("finishRun"));
    }

    @Test
    void finish_shouldAwaitTheQueuedRunHistoryWrites_withoutTheInterrupt_beforeWritingTheEnd() {
        when(config.getExecutionMode()).thenReturn(ExecutionMode.UNATTENDED);
        service.start("Checkout");
        var interruptedDuringAwait = new boolean[]{true};
        doAnswer(_ -> {
            interruptedDuringAwait[0] = Thread.currentThread().isInterrupted();
            return null;
        }).when(persistence).awaitRunHistoryWrites();

        Thread.currentThread().interrupt();
        try {
            service.finish(ExecutionRun.Status.ABORTED);
        } finally {
            Thread.interrupted();
        }

        assertThat(interruptedDuringAwait[0]).isFalse();
        var order = inOrder(persistence, repository);
        order.verify(persistence).awaitRunHistoryWrites();
        order.verify(repository).finishRun(any(), any(), eq(ExecutionRun.Status.ABORTED));
    }

    @Test
    void finish_shouldDoNothing_whenNoRunWasStarted() {
        service.finish(ExecutionRun.Status.PASSED);

        verifyNoInteractions(repository);
    }

    private void runPersistedWritesAtOnce() {
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(persistence).persistRunHistory(any(), anyString());
    }
}
