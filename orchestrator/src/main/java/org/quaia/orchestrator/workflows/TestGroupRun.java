// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.utils.TaskContext;
import org.quaia.orchestrator.agents.AgentRecovery;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import static java.lang.Math.min;
import static java.util.Collections.synchronizedList;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.quotedList;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;
import static org.quaia.core.utils.CommonUtils.sleepOrCancel;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;
import static org.quaia.orchestrator.agents.AgentRegistry.hostOf;
import static org.quaia.orchestrator.workflows.SingleTestRun.describeExecutionSystem;
import static org.quaia.orchestrator.workflows.SingleTestRun.errorRun;
import static org.quaia.orchestrator.workflows.SingleTestRun.keyOf;

/**
 * Runs the test cases of one test type on its agents: one worker per agent takes test cases from a shared queue until it is drained,
 * a broken agent's test case goes to another agent of the group, and the cases no agent remained for become error results.
 */
@Singleton
final class TestGroupRun {
    private static final Logger LOG = LoggerFactory.getLogger(TestGroupRun.class);
    static final Duration BUSY_AGENT_POLL_INTERVAL = Duration.ofSeconds(1);
    private static final String NOT_EXECUTED = "Not executed: no execution agent remained available to run this test case.";

    private final SingleTestRun singleTestRun;
    private final AgentRegistry registry;
    private final AgentRecovery recovery;
    private final ErrorRecorder errors;
    private final BudgetManager budgetManager;
    private final InstantSource clock;
    private final Duration busyAgentPollInterval;

    @Inject
    TestGroupRun(@NotNull SingleTestRun singleTestRun, @NotNull AgentRegistry registry, @NotNull AgentRecovery recovery,
                 @NotNull ErrorRecorder errors, @NotNull BudgetManager budgetManager) {
        this(singleTestRun, registry, recovery, errors, budgetManager, InstantSource.system(), BUSY_AGENT_POLL_INTERVAL);
    }

    TestGroupRun(SingleTestRun singleTestRun, AgentRegistry registry, AgentRecovery recovery, ErrorRecorder errors,
                 BudgetManager budgetManager, InstantSource clock, Duration busyAgentPollInterval) {
        this.singleTestRun = singleTestRun;
        this.registry = registry;
        this.recovery = recovery;
        this.errors = errors;
        this.budgetManager = budgetManager;
        this.clock = clock;
        this.busyAgentPollInterval = busyAgentPollInterval;
    }

    /**
     * Runs the test cases on the registered ones of the agents and returns their results, nothing when no agent is registered.
     *
     * @throws CancellationException when the calling thread is interrupted; every worker is cancelled
     */
    @NotNull List<TestCaseRun> run(@NotNull String testType, @NotNull List<StoredTestCase> testCases, @NotNull List<String> agentIds) {
        var poolAgentIds = agentIds.stream().filter(registry::contains).toList();
        LOG.info("Starting execution of {} tests for type: '{}' using agents: {}", testCases.size(), testType,
                quotedList(poolAgentIds.stream().map(registry::nameOf).toList()));
        if (poolAgentIds.isEmpty()) {
            LOG.warn("No agents available for test type '{}', skipping execution.", testType);
            return List.of();
        }
        var queue = new TestCaseQueue(testCases);
        var results = synchronizedList(new ArrayList<TestCaseRun>());
        // An agent beyond the number of test cases gets no worker, but stays in the pool as a failover target.
        var workerAgentIds = poolAgentIds.subList(0, min(poolAgentIds.size(), testCases.size()));
        TaskContext.capture(budgetManager).runForEachToTheEnd(workerAgentIds,
                agentId -> new Worker(agentId, testType, queue, results, poolAgentIds).work());
        var allResults = new ArrayList<>(results);
        for (var testCase : queue.left()) {
            LOG.error("Test case {} was not executed: no execution agent remained available.", keyOf(testCase));
            var now = clock.instant();
            allResults.add(errorRun(testCase, List.of(), NOT_EXECUTED, now, now, null, null));
        }
        return List.copyOf(allResults);
    }

    /** One agent's worker of a group run, which ends when its agent is broken or the group's queue is drained. */
    private final class Worker {
        private final String agentId;
        private final String testType;
        private final TestCaseQueue queue;
        private final List<TestCaseRun> results;
        private final List<String> poolAgentIds;
        private @Nullable StoredTestCase unsettled;

        private Worker(String agentId, String testType, TestCaseQueue queue, List<TestCaseRun> results, List<String> poolAgentIds) {
            this.agentId = agentId;
            this.testType = testType;
            this.queue = queue;
            this.results = results;
            this.poolAgentIds = poolAgentIds;
        }

        private Void work() {
            LOG.info("Agent worker started for agent {}", agentId);
            try {
                runTestCases();
            } catch (CancellationException cancellation) {
                errors.record("Agent worker for %s was cancelled.".formatted(agentId), null, agentId, cancellation);
                throw cancellation;
            } catch (RuntimeException | Error failure) {
                var message = "Unexpected error in agent worker %s on host '%s': %s".formatted(agentId,
                        hostOf(registry.cardOf(agentId).orElse(null)), errorMessageOf(failure));
                errors.record(message, null, null, failure);
                if (failure instanceof Error error) {
                    throw error;
                }
            } finally {
                // A test case the worker took but did not settle would keep the other workers waiting for it forever.
                if (unsettled != null) {
                    queue.handBack(unsettled);
                }
            }
            return null;
        }

        private void runTestCases() {
            while (true) {
                var status = registry.statusOf(agentId);
                if (status == BROKEN) {
                    LOG.warn("Agent {} is BROKEN. Worker stopping.", agentId);
                    return;
                }
                if (status != AVAILABLE) {
                    pauseWhileBusy();
                    continue;
                }
                var next = queue.take();
                if (next.isEmpty()) {
                    LOG.debug("Agent worker for {} stopping gracefully.", agentId);
                    return;
                }
                unsettled = next.get();
                if (!runOrHandOver(next.get())) {
                    return;
                }
            }
        }

        private void pauseWhileBusy() {
            sleepOrCancel(busyAgentPollInterval, "Waiting for a busy agent was cancelled.");
        }

        // Tells whether the worker goes on: a failed run marks its agent broken and hands the test case to the group or fails it.
        private boolean runOrHandOver(StoredTestCase testCase) {
            try {
                results.addAll(singleTestRun.run(agentId, testCase, testType, false));
                settle(queue::done);
                return true;
            } catch (CancellationException cancellation) {
                throw cancellation;
            } catch (RuntimeException failure) {
                rethrowIfCancelled("The execution of test case %s".formatted(keyOf(testCase)), failure);
                var card = registry.cardOf(agentId).orElse(null);
                LOG.error("Error in worker for agent {} on host '{}'.", agentId, hostOf(card), failure);
                markBroken();
                if (isAnotherAgentAlive()) {
                    LOG.info("Agent {} broken, but other agents available. Re-queueing task.", agentId);
                    settle(() -> queue.handBack(testCase));
                } else {
                    LOG.error("All agents for this group are broken. Returning failed result for test case {}.", keyOf(testCase));
                    var agentInfo = singleTestRun.agentInfoOf(agentId);
                    var now = clock.instant();
                    results.add(errorRun(testCase, List.of(), "All agents failed. Last error from %s: %s".formatted(registry.nameOf(agentId),
                            errorMessageOf(failure)), now, now, "%s (Failed - No Retry Available)".formatted(
                            describeExecutionSystem(agentInfo)), agentInfo));
                    settle(queue::done);
                }
                return false;
            }
        }

        private void settle(Runnable settlement) {
            settlement.run();
            unsettled = null;
        }

        // The dispatch may have marked the agent broken already, together with the task it got stuck on, which must stay tracked.
        private void markBroken() {
            if (registry.statusOf(agentId) != BROKEN) {
                registry.updateStatus(agentId, BROKEN, TASK_STUCK, null);
                recovery.enqueue(agentId);
            }
        }

        private boolean isAnotherAgentAlive() {
            return poolAgentIds.stream()
                    .filter(otherId -> !otherId.equals(agentId))
                    .anyMatch(otherId -> registry.statusOf(otherId) != BROKEN);
        }
    }

    /**
     * The test cases of a group run: drained when every test case is done, a handed-back one counting as not done; thread-safe.
     */
    private static final class TestCaseQueue {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private final Deque<StoredTestCase> waiting;
        private int unfinished;

        private TestCaseQueue(List<StoredTestCase> testCases) {
            this.waiting = new ArrayDeque<>(testCases);
            this.unfinished = testCases.size();
        }

        /** Waits for the next test case; nothing once the queue is drained. */
        private Optional<StoredTestCase> take() {
            lock.lock();
            try {
                while (waiting.isEmpty() && unfinished > 0) {
                    changed.await();
                }
                return Optional.ofNullable(waiting.poll());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw cancellationOf("Waiting for the next test case was cancelled.", e);
            } finally {
                lock.unlock();
            }
        }

        private void done() {
            lock.lock();
            try {
                unfinished--;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        private void handBack(StoredTestCase testCase) {
            lock.lock();
            try {
                waiting.addLast(testCase);
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        private List<StoredTestCase> left() {
            lock.lock();
            try {
                return List.copyOf(waiting);
            } finally {
                lock.unlock();
            }
        }
    }
}
