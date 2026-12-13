// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.AgentInfo;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.manager.BudgetManager;
import org.quaia.orchestrator.agents.AgentRecovery;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;
import static org.quaia.orchestrator.workflows.SingleTestRunTest.card;

@Timeout(10)
class TestGroupRunTest {
    private static final Instant NOW = Instant.parse("2026-11-17T13:05:02Z");
    private static final AgentInfo AGENT_INFO = new AgentInfo("Agent 1", "1.0.0", "Staging");

    private final SingleTestRun singleTestRun = mock(SingleTestRun.class);
    private final AgentRegistry registry = mock(AgentRegistry.class);
    private final AgentRecovery recovery = mock(AgentRecovery.class);
    private final ErrorRecorder errors = mock(ErrorRecorder.class);
    private final TestGroupRun groupRun = new TestGroupRun(singleTestRun, registry, recovery, errors, new BudgetManager(new AgentConfig()),
            InstantSource.fixed(NOW), Duration.ofMillis(10));

    @BeforeEach
    void setUp() {
        when(registry.contains(anyString())).thenReturn(true);
        when(registry.statusOf(anyString())).thenReturn(AVAILABLE);
        when(registry.nameOf(anyString())).thenAnswer(invocation -> "Name of %s".formatted((String) invocation.getArgument(0)));
        when(registry.cardOf(anyString())).thenReturn(Optional.of(card("Agent 1", "1.0.0")));
        when(singleTestRun.agentInfoOf(anyString())).thenReturn(AGENT_INFO);
        when(singleTestRun.run(anyString(), any(), anyString(), anyBoolean()))
                .thenAnswer(invocation -> passed(invocation.getArgument(1)));
    }

    @Test
    void run_shouldExecuteEveryTestCaseOnTheGroupsAgents_andReturnTheirResults() {
        var logged = loggedMessagesOf(TestGroupRun.class,
                () -> assertThat(groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1", "a-2")))
                        .extracting(TestCaseRun::testCaseKey).containsExactlyInAnyOrder("TC-1", "TC-2"));

        assertThat(logged).contains("Starting execution of 2 tests for type: 'ui' using agents: ['Name of a-1', 'Name of a-2']");
        verify(singleTestRun).run(anyString(), eq(testCase("TC-1")), eq("ui"), eq(false));
        verify(singleTestRun).run(anyString(), eq(testCase("TC-2")), eq("ui"), eq(false));
    }

    @Test
    void run_shouldStartOneWorkerPerTestCase_andKeepTheOtherAgentsAsFailoverTargets() {
        var usedAgents = ConcurrentHashMap.<String>newKeySet();
        doAnswer(invocation -> {
            usedAgents.add(invocation.getArgument(0));
            return passed(invocation.getArgument(1));
        }).when(singleTestRun).run(anyString(), any(), anyString(), anyBoolean());

        var logged = loggedMessagesOf(TestGroupRun.class,
                () -> groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1", "a-2", "a-3", "a-4", "a-5")));

        assertThat(usedAgents).isSubsetOf(Set.of("a-1", "a-2"));
        assertThat(logged).filteredOn(line -> line.startsWith("Agent worker started"))
                .containsExactlyInAnyOrder("Agent worker started for agent a-1", "Agent worker started for agent a-2");
    }

    @Test
    void run_shouldLeaveOutUnregisteredAgents_andSkipTheGroup_whenNoneIsRegistered() {
        when(registry.contains(anyString())).thenReturn(false);

        var logged = loggedMessagesOf(TestGroupRun.class, () -> assertThat(groupRun.run("api", List.of(testCase("TC-1")), List.of("gone")))
                .isEmpty());

        assertThat(logged).containsExactly("Starting execution of 1 tests for type: 'api' using agents: []",
                "No agents available for test type 'api', skipping execution.");
        verifyNoInteractions(singleTestRun);
    }

    @Test
    void run_shouldReportTheQueuedTestCasesAsNotExecuted_whenEveryWorkersAgentIsBroken() {
        when(registry.statusOf("a-1")).thenReturn(BROKEN);

        var results = new AtomicReference<List<TestCaseRun>>();
        var logged = loggedMessagesOf(TestGroupRun.class,
                () -> results.set(groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1"))));

        assertThat(results.get()).extracting(TestCaseRun::testCaseKey, TestCaseRun::testExecutionStatus, TestCaseRun::generalErrorMessage,
                TestCaseRun::startTimestamp, TestCaseRun::endTimestamp).containsExactly(
                tuple("TC-1", ERROR, "Not executed: no execution agent remained available to run this test case.",
                        NOW, NOW),
                tuple("TC-2", ERROR, "Not executed: no execution agent remained available to run this test case.",
                        NOW, NOW));
        assertThat(results.get()).allSatisfy(result -> {
            assertThat(result.systemDescription()).isNull();
            assertThat(result.agentInfo()).isNull();
            assertThat(result.testCase()).isNotNull();
        });
        assertThat(logged).contains("Agent a-1 is BROKEN. Worker stopping.",
                "Test case TC-1 was not executed: no execution agent remained available.",
                "Test case TC-2 was not executed: no execution agent remained available.");
        verifyNoInteractions(singleTestRun);
    }

    @Test
    void worker_shouldWaitWhileItsAgentIsBusy_andRunTheTestCaseOnceItIsAvailable() {
        when(registry.statusOf("a-1")).thenReturn(BUSY, BUSY, AVAILABLE);

        assertThat(groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1"))).extracting(TestCaseRun::testExecutionStatus)
                .containsExactly(PASSED);
    }

    @Test
    void worker_shouldMarkItsAgentBrokenAndHandTheTestCaseBack_whenAnotherAgentOfTheGroupIsAlive() {
        doThrow(new IllegalStateException("iterator finished")).when(singleTestRun).run(eq("a-1"), any(), anyString(), anyBoolean());
        when(registry.statusOf("a-1")).thenReturn(AVAILABLE, AVAILABLE);

        var results = new AtomicReference<List<TestCaseRun>>();
        var logged = loggedMessagesOf(TestGroupRun.class,
                () -> results.set(groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1", "a-2"))));

        verify(registry).updateStatus("a-1", BROKEN, TASK_STUCK, null);
        verify(recovery).enqueue("a-1");
        assertThat(logged).contains("Error in worker for agent a-1 on host 'exec-host'.",
                "Agent a-1 broken, but other agents available. Re-queueing task.");
        // a-2 has no worker in a group of one test case, so the handed-back case is left over
        assertThat(results.get()).extracting(TestCaseRun::generalErrorMessage)
                .containsExactly("Not executed: no execution agent remained available to run this test case.");
    }

    @Test
    void worker_shouldRunAHandedBackTestCaseOnAnotherAgentsWorker() {
        doThrow(new IllegalStateException("iterator finished")).when(singleTestRun).run(eq("a-1"), any(), anyString(), anyBoolean());

        var results = groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1", "a-2"));

        assertThat(results).extracting(TestCaseRun::testCaseKey, TestCaseRun::testExecutionStatus).containsExactlyInAnyOrder(
                tuple("TC-1", PASSED), tuple("TC-2", PASSED));
    }

    @Test
    void worker_shouldReturnAnErrorResult_whenNoOtherAgentOfTheGroupIsAlive() {
        doThrow(new IllegalStateException("iterator finished")).when(singleTestRun).run(anyString(), any(), anyString(), anyBoolean());
        when(registry.statusOf("a-1")).thenReturn(AVAILABLE, AVAILABLE);
        when(registry.statusOf("a-2")).thenReturn(BROKEN);
        when(registry.nameOf("a-1")).thenReturn("Agent 1");

        var results = new AtomicReference<List<TestCaseRun>>();
        var logged = loggedMessagesOf(TestGroupRun.class, () -> results.set(groupRun.run("ui", List.of(testCase("TC-1")),
                List.of("a-1", "a-2"))));

        assertThat(results.get()).singleElement().satisfies(result -> {
            assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
            assertThat(result.generalErrorMessage()).isEqualTo("All agents failed. Last error from Agent 1: iterator finished");
            assertThat(result.systemDescription())
                    .isEqualTo("Agent: Agent 1 (version 1.0.0), Environment: Staging (Failed - No Retry Available)");
            assertThat(result.agentInfo()).isEqualTo(AGENT_INFO);
            assertThat(result.startTimestamp()).isEqualTo(NOW);
        });
        assertThat(logged).contains("All agents for this group are broken. Returning failed result for test case TC-1.");
    }

    @Test
    void worker_shouldKeepTheStuckTaskOfAnAgentTheDispatchMarkedBroken() {
        doThrow(new IllegalStateException("iterator finished")).when(singleTestRun).run(anyString(), any(), anyString(), anyBoolean());
        when(registry.statusOf("a-1")).thenReturn(AVAILABLE, BROKEN);

        groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1"));

        verify(registry, never()).updateStatus(anyString(), any(), any(), any());
        verifyNoInteractions(recovery);
    }

    @Test
    void worker_shouldHandTheTestCaseBackWithoutRecovery_whenTheDispatchMarkedItsAgentBrokenAndAnotherAgentIsAlive() {
        var firstAgentFailed = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstAgentFailed.countDown();
            throw new IllegalStateException("iterator finished");
        }).when(singleTestRun).run(eq("a-1"), any(), anyString(), anyBoolean());
        doAnswer(invocation -> {
            assertThat(firstAgentFailed.await(5, SECONDS)).isTrue();
            return passed(invocation.getArgument(1));
        }).when(singleTestRun).run(eq("a-2"), any(), anyString(), anyBoolean());
        when(registry.statusOf("a-1")).thenReturn(AVAILABLE, BROKEN);

        var results = new AtomicReference<List<TestCaseRun>>();
        var logged = loggedMessagesOf(TestGroupRun.class,
                () -> results.set(groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1", "a-2"))));

        verify(registry, never()).updateStatus(anyString(), any(), any(), any());
        verifyNoInteractions(recovery);
        assertThat(logged).contains("Agent a-1 broken, but other agents available. Re-queueing task.");
        assertThat(results.get()).extracting(TestCaseRun::testCaseKey, TestCaseRun::testExecutionStatus).containsExactlyInAnyOrder(
                tuple("TC-1", PASSED), tuple("TC-2", PASSED));
    }

    @Test
    void worker_shouldRecordAnUnexpectedErrorAndStop() {
        var failure = new IllegalStateException("registry down");
        when(registry.statusOf("a-1")).thenThrow(failure);
        when(registry.cardOf("a-1")).thenReturn(Optional.empty());

        groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1"));

        verify(errors).record("Unexpected error in agent worker a-1 on host 'unknown': registry down", null, null, failure);
    }

    @Test
    void worker_shouldRecordAnErrorAndRethrowIt() {
        doThrow(new OutOfMemoryError("heap")).when(singleTestRun).run(anyString(), any(), anyString(), anyBoolean());

        assertThatThrownBy(() -> groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1"))).isExactlyInstanceOf(OutOfMemoryError.class);
        verify(errors).record(eq("Unexpected error in agent worker a-1 on host 'exec-host': heap"), any(), any(),
                any(OutOfMemoryError.class));
    }

    @Test
    void run_shouldCancelEveryWorkerAndRecordIt_whenTheCallerIsInterrupted() throws Exception {
        var started = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("The dispatch was cancelled.");
            }
            return null;
        }).when(singleTestRun).run(anyString(), any(), anyString(), anyBoolean());
        var failure = new AtomicReference<Throwable>();
        var caller = Thread.ofVirtual().start(() -> {
            try {
                groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1"));
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        assertThat(started.await(5, SECONDS)).isTrue();

        caller.interrupt();
        caller.join(5_000);

        assertThat(failure.get()).isInstanceOf(CancellationException.class);
        verify(errors).record(eq("Agent worker for a-1 was cancelled."), any(), eq("a-1"), any(CancellationException.class));
    }

    @Test
    void run_shouldWaitForTheAgentOfABusyWorker_andEndOnceItIsAvailable_whenTheQueueIsDrained() throws Exception {
        var drained = new CountDownLatch(2);
        var checksAfterDrain = new AtomicInteger();
        doAnswer(invocation -> {
            drained.countDown();
            return passed(invocation.getArgument(1));
        }).when(singleTestRun).run(eq("a-1"), any(), anyString(), anyBoolean());
        when(registry.statusOf("a-2")).thenAnswer(_ -> {
            if (drained.getCount() > 0) {
                return BUSY;
            }
            return checksAfterDrain.incrementAndGet() < 3 ? BUSY : AVAILABLE;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = executor.submit(() -> groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1", "a-2")));

            assertThat(results.get(5, TimeUnit.SECONDS)).hasSize(2);
        }
        assertThat(checksAfterDrain).hasValue(3);
        verify(singleTestRun, never()).run(eq("a-2"), any(), anyString(), anyBoolean());
    }

    @Test
    void run_shouldCancelAWorkerWaitingForItsBusyAgent_whenTheCallerIsInterrupted() throws Exception {
        var busyChecks = new CountDownLatch(2);
        when(registry.statusOf("a-1")).thenAnswer(_ -> {
            busyChecks.countDown();
            return BUSY;
        });
        var failure = new AtomicReference<Throwable>();
        var caller = Thread.ofVirtual().start(() -> {
            try {
                groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1"));
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        assertThat(busyChecks.await(5, SECONDS)).isTrue();

        caller.interrupt();
        caller.join(5_000);

        assertThat(failure.get()).isInstanceOf(CancellationException.class);
        verify(errors).record(eq("Agent worker for a-1 was cancelled."), any(), eq("a-1"), any(CancellationException.class));
        verifyNoInteractions(singleTestRun);
    }

    @Test
    @Timeout(10)
    void worker_shouldHandItsTestCaseBackToTheGroup_whenItsFailureHandlingFails() {
        var otherAgentRuns = new CountDownLatch(1);
        var failure = new IllegalStateException("registry down");
        doAnswer(_ -> {
            otherAgentRuns.countDown();
            throw new IllegalStateException("iterator finished");
        }).when(singleTestRun).run(eq("a-1"), any(), anyString(), anyBoolean());
        doAnswer(invocation -> {
            otherAgentRuns.await(5, SECONDS);
            return passed(invocation.getArgument(1));
        }).when(singleTestRun).run(eq("a-2"), any(), anyString(), anyBoolean());
        doThrow(failure).when(registry).updateStatus(eq("a-1"), any(), any(), any());

        var results = groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1", "a-2"));

        assertThat(results).extracting(TestCaseRun::testCaseKey, TestCaseRun::testExecutionStatus).containsExactlyInAnyOrder(
                tuple("TC-1", PASSED), tuple("TC-2", PASSED));
        verify(errors).record("Unexpected error in agent worker a-1 on host 'exec-host': registry down", null, null, failure);
    }

    @Test
    @Timeout(10)
    void worker_shouldHandItsTestCaseBackToTheGroup_whenItsRunEndsWithAnError() {
        var otherAgentRuns = new CountDownLatch(1);
        doAnswer(_ -> {
            otherAgentRuns.countDown();
            throw new OutOfMemoryError("heap");
        }).when(singleTestRun).run(eq("a-1"), any(), anyString(), anyBoolean());
        doAnswer(invocation -> {
            otherAgentRuns.await(5, SECONDS);
            return passed(invocation.getArgument(1));
        }).when(singleTestRun).run(eq("a-2"), any(), anyString(), anyBoolean());

        assertThatThrownBy(() -> groupRun.run("ui", List.of(testCase("TC-1"), testCase("TC-2")), List.of("a-1", "a-2")))
                .isExactlyInstanceOf(OutOfMemoryError.class);
        verify(singleTestRun, times(2)).run(eq("a-2"), any(), anyString(), anyBoolean());
    }

    @Test
    void worker_shouldStopAsCancelled_withoutMarkingItsAgentBroken_whenAnInterruptedRunFailsOtherwise() {
        doAnswer(_ -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The call was interrupted");
        }).when(singleTestRun).run(anyString(), any(), anyString(), anyBoolean());

        assertThatThrownBy(() -> groupRun.run("ui", List.of(testCase("TC-1")), List.of("a-1")))
                .isInstanceOf(CancellationException.class).hasMessage("The execution of test case TC-1 was cancelled.");
        verify(registry, never()).updateStatus(anyString(), any(), any(), any());
        verifyNoInteractions(recovery);
        verify(errors).record(eq("Agent worker for a-1 was cancelled."), any(), eq("a-1"), any(CancellationException.class));
    }

    private static StoredTestCase testCase(String key) {
        return new StoredTestCase(key, List.of("ui"), "Name of %s".formatted(key), "Sum", "", "", List.of(), "STORY-1", List.of());
    }

    private static List<TestCaseRun> passed(StoredTestCase testCase) {
        return List.of(new TestCaseRun(List.of(), testCase.key(), testCase.name(), PASSED, "", List.of(),
                Instant.parse("2026-05-04T10:00:00Z"), Instant.parse("2026-05-04T10:05:00Z"), "system", null, testCase, AGENT_INFO, List.of()));
    }
}
