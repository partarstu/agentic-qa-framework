// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.tools.ActivityTools;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_NAME;
import static org.quaia.core.logging.StructuredLogFieldsProvider.TASK_ID;

class TaskContextTest {
    private final BudgetManager budgetManager = new BudgetManager(new AgentConfig());

    @BeforeEach
    void setUp() {
        MDC.put(AGENT_NAME, "Jira Requirements Reviewer");
        MDC.put(TASK_ID, "task-1");
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void wrap_shouldRunTheWorkOnAnotherThreadWithTheLogFieldsOfTheTask() throws Exception {
        var context = TaskContext.capture(budgetManager);

        var logFields = onVirtualThread(context.wrap(() -> Map.of(AGENT_NAME, MDC.get(AGENT_NAME), TASK_ID, MDC.get(TASK_ID))));

        assertThat(logFields).containsExactlyInAnyOrderEntriesOf(Map.of(AGENT_NAME, "Jira Requirements Reviewer", TASK_ID, "task-1"));
    }

    @Test
    void runForEach_shouldRunEveryElementAtTheSameTimeInTheTasksContext_andReturnTheFinishedRunsInTheirOrder() {
        var context = budgetManager.callInTask("bound-task", () -> TaskContext.capture(budgetManager));
        var started = new CountDownLatch(3);

        var runs = context.runForEach(List.of("a", "b", "a"), element -> {
            started.countDown();
            awaitQuietly(started);
            if (element.equals("b")) {
                throw new IllegalStateException("b failed");
            }
            return "%s in %s of %s".formatted(element, budgetManager.activeTaskId(), MDC.get(TASK_ID));
        });

        assertThat(runs).hasSize(3).allMatch(Future::isDone);
        assertThat(runs.get(0).resultNow()).isEqualTo("a in bound-task of task-1");
        assertThat(runs.get(1).exceptionNow()).hasMessage("b failed");
        assertThat(runs.get(2).resultNow()).isEqualTo("a in bound-task of task-1");
    }

    @Test
    void runForEachToTheEnd_shouldRunEveryElementAtTheSameTimeInTheTasksContext_andReturnTheResultsInTheirOrder() {
        var context = budgetManager.callInTask("bound-task", () -> TaskContext.capture(budgetManager));
        var started = new CountDownLatch(3);

        var results = context.runForEachToTheEnd(List.of("a", "b", "c"), element -> {
            started.countDown();
            awaitQuietly(started);
            return "%s in %s of %s".formatted(element, budgetManager.activeTaskId(), MDC.get(TASK_ID));
        });

        assertThat(results).containsExactly("a in bound-task of task-1", "b in bound-task of task-1", "c in bound-task of task-1");
    }

    @Test
    void runForEachToTheEnd_shouldLetEveryRunEnd_andThrowTheFailureOfTheFirstFailedElement_whenRunsFail() {
        var finished = Collections.synchronizedList(new ArrayList<String>());
        var otherFailuresSeen = new CountDownLatch(1);

        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runForEachToTheEnd(List.of("a", "b", "c"), element -> {
            switch (element) {
                case "a" -> {
                    awaitQuietly(otherFailuresSeen);
                    finished.add(element);
                    throw new IllegalArgumentException("a failed");
                }
                case "b" -> {
                    finished.add(element);
                    otherFailuresSeen.countDown();
                    throw new IllegalStateException("b failed");
                }
                default -> {
                    finished.add(element);
                    return element;
                }
            }
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("a failed");
        assertThat(finished).containsExactlyInAnyOrder("a", "b", "c");
    }

    @Test
    void runForEachToTheEnd_shouldThrowTheErrorOfAFailedRunAsItIs() {
        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runForEachToTheEnd(List.of("a"), _ -> {
            throw new OutOfMemoryError("no heap");
        })).isInstanceOf(OutOfMemoryError.class).hasMessage("no heap");
    }

    @Test
    void runForEachToTheEnd_shouldReturnNothing_forNoElements() {
        assertThat(TaskContext.capture(budgetManager).runForEachToTheEnd(List.<String>of(), element -> element)).isEmpty();
    }

    @Test
    void runForEachToTheEnd_shouldInterruptEveryRunAndThrowACancellation_whenTheCallerIsInterruptedWhileItWaits() throws Exception {
        var context = TaskContext.capture(budgetManager);
        var started = new CountDownLatch(2);
        var failure = new AtomicReference<RuntimeException>();
        var runsInterrupted = new CountDownLatch(2);

        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var caller = executor.submit(() -> {
                try {
                    context.runForEachToTheEnd(List.of("a", "b"), element -> {
                        started.countDown();
                        if (isInterruptedWhileAwaiting(new CountDownLatch(1))) {
                            runsInterrupted.countDown();
                        }
                        return element;
                    });
                } catch (CancellationException e) {
                    failure.set(e);
                }
            });
            assertThat(started.await(10, SECONDS)).isTrue();
            caller.cancel(true);
        }

        assertThat(runsInterrupted.getCount()).isZero();
        assertThat(failure.get()).isInstanceOf(CancellationException.class)
                .hasMessage("Interrupted while waiting for 2 run(s) of the task");
    }

    @Test
    void runForEachSettled_shouldHandEverySuccessInTheOrderOfTheElements_andReturnTheFailuresOfTheOthers() {
        var successes = new ArrayList<String>();

        var failures = TaskContext.capture(budgetManager).runForEachSettled(List.of("a", "b", "c"), element -> {
            if (element.equals("b")) {
                throw new IllegalStateException("b failed");
            }
            return "%s in %s".formatted(element, MDC.get(TASK_ID));
        }, (element, result) -> successes.add("%s=%s".formatted(element, result)));

        assertThat(successes).containsExactly("a=a in task-1", "c=c in task-1");
        assertThat(failures).singleElement().satisfies(failure -> {
            assertThat(failure.element()).isEqualTo("b");
            assertThat(failure.cause()).hasMessage("b failed");
        });
    }

    @Test
    void runForEachSettled_shouldThrowTheExhaustedBudgetOfARun_afterTheConsumerTookEveryResult() {
        var successes = new ArrayList<String>();

        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runForEachSettled(List.of("a", "b"), element -> {
            if (element.equals("b")) {
                throw new BudgetExceededException("Token budget exceeded: 2 > 1");
            }
            return element;
        }, (element, _) -> successes.add(element)))
                .isInstanceOf(BudgetExceededException.class).hasMessage("Token budget exceeded: 2 > 1");
        assertThat(successes).containsExactly("a");
    }

    @Test
    void runForEachSettled_shouldThrowTheExhaustedBudgetTheCheckFinds_whenARunFailedForAnotherReason() {
        budgetManager.consumeTokens(new TokenUsageRecord("main", "anthropic", "claude", "claude", "claude", null, 1, 2_000_000, 0, 0,
                0, 0, 0));

        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runForEachSettled(List.of("a"), _ -> {
            throw new IllegalStateException("the request failed");
        }, (_, _) -> {
        })).isInstanceOf(BudgetExceededException.class).hasMessageStartingWith("Token budget exceeded");
    }

    @Test
    void runForEachSettled_shouldThrowTheErrorOfAFailedRunAsItIs() {
        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runForEachSettled(List.of("a"), _ -> {
            throw new OutOfMemoryError("no heap");
        }, (_, _) -> {
        })).isInstanceOf(OutOfMemoryError.class).hasMessage("no heap");
    }

    @Test
    void callWithin_shouldReturnTheResultOfTheWorkRunInTheTasksContext() throws Exception {
        var result = TaskContext.capture(budgetManager).callWithin(Duration.ofSeconds(5), () -> MDC.get(TASK_ID));

        assertThat(result).isEqualTo("task-1");
    }

    @Test
    void callWithin_shouldInterruptTheWorkAndThrowATimeout_whenTheWorkTakesLongerThanTheTimeout() {
        var interrupted = new AtomicBoolean();

        assertThatThrownBy(() -> TaskContext.capture(budgetManager).callWithin(Duration.ofMillis(50), () -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException _) {
                interrupted.set(true);
            }
            return "never";
        })).isInstanceOf(TimeoutException.class);
        assertThat(interrupted).isTrue();
    }

    @Test
    void callWithin_shouldThrowTheExceptionTheWorkFailedWith() {
        assertThatThrownBy(() -> TaskContext.capture(budgetManager).callWithin(Duration.ofSeconds(5), () -> {
            throw new IllegalArgumentException("bad input");
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("bad input");
    }

    @Test
    void runForEachFailingFast_shouldRunEveryElementAtTheSameTimeInTheTasksContext_andReturnTheResultsInTheirOrder() {
        var context = budgetManager.callInTask("bound-task", () -> TaskContext.capture(budgetManager));
        var started = new CountDownLatch(3);

        var results = context.runForEachFailingFast(List.of("a", "b", "c"), element -> {
            started.countDown();
            awaitQuietly(started);
            return "%s in %s of %s".formatted(element, budgetManager.activeTaskId(), MDC.get(TASK_ID));
        });

        assertThat(results).containsExactly("a in bound-task of task-1", "b in bound-task of task-1", "c in bound-task of task-1");
    }

    @Test
    void runForEachFailingFast_shouldCancelTheOtherRuns_whenOneOfThemFails() {
        var cancelled = new AtomicBoolean();
        var aWaits = new CountDownLatch(1);

        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runForEachFailingFast(List.of("a", "b"), element -> {
            if (element.equals("b")) {
                // Failing before "a" runs would cancel it before it could observe the cancellation.
                isInterruptedWhileAwaiting(aWaits);
                throw new IllegalArgumentException("b failed");
            }
            aWaits.countDown();
            cancelled.set(isInterruptedWhileAwaiting(new CountDownLatch(1)));
            return element;
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("b failed");
        assertThat(cancelled).isTrue();
    }

    @Test
    void runForEachFailingFast_shouldThrowTheErrorOfAFailedRunAsItIs() {
        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runForEachFailingFast(List.of("a"), _ -> {
            throw new OutOfMemoryError("no heap");
        })).isInstanceOf(OutOfMemoryError.class).hasMessage("no heap");
    }

    @Test
    void runForEachFailingFast_shouldCancelTheRunsAndKeepTheInterrupt_whenTheCallerIsInterruptedWhileItWaits() throws Exception {
        var context = TaskContext.capture(budgetManager);
        var started = new CountDownLatch(2);
        var failure = new AtomicReference<RuntimeException>();
        var keptInterrupt = new AtomicBoolean();
        var runsInterrupted = new CountDownLatch(2);

        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var caller = executor.submit(() -> {
                try {
                    context.runForEachFailingFast(List.of("a", "b"), element -> {
                        started.countDown();
                        if (isInterruptedWhileAwaiting(new CountDownLatch(1))) {
                            runsInterrupted.countDown();
                        }
                        return element;
                    });
                } catch (IllegalStateException e) {
                    failure.set(e);
                    keptInterrupt.set(Thread.currentThread().isInterrupted());
                }
            });
            assertThat(started.await(10, SECONDS)).isTrue();
            caller.cancel(true);
        }

        assertThat(failure.get()).hasMessageContaining("Interrupted while waiting for 2 run");
        assertThat(keptInterrupt).isTrue();
        assertThat(runsInterrupted.await(10, SECONDS)).isTrue();
    }

    @Test
    void runFirstThenForEach_shouldFinishTheFirstRunBeforeStartingTheOthers_andReturnTheResultsInTheirOrderInTheTasksContext() {
        var context = budgetManager.callInTask("bound-task", () -> TaskContext.capture(budgetManager));
        var events = Collections.synchronizedList(new ArrayList<String>());

        var results = context.runFirstThenForEach(List.of("a", "b", "c"), element -> {
            events.add("start " + element);
            events.add("end " + element);
            return "%s in %s of %s".formatted(element, budgetManager.activeTaskId(), MDC.get(TASK_ID));
        });

        assertThat(results).containsExactly("a in bound-task of task-1", "b in bound-task of task-1", "c in bound-task of task-1");
        assertThat(events.subList(0, 2)).containsExactly("start a", "end a");
        assertThat(events).hasSize(6);
    }

    @Test
    void runFirstThenForEach_shouldRunTheOthersAtTheSameTime() {
        var context = TaskContext.capture(budgetManager);
        var secondStarted = new CountDownLatch(1);

        var results = context.runFirstThenForEach(List.of("first", "third", "second"), element -> switch (element) {
            case "second" -> {
                secondStarted.countDown();
                yield 2;
            }
            // Run one after the other, the third would wait for the second in vain.
            case "third" -> {
                awaitQuietly(secondStarted);
                yield 3;
            }
            default -> 1;
        });

        assertThat(results).containsExactly(1, 3, 2);
    }

    @Test
    void runFirstThenForEach_shouldReturnNothing_forNoElements() {
        assertThat(TaskContext.capture(budgetManager).runFirstThenForEach(List.of(), element -> element)).isEmpty();
    }

    @Test
    void runFirstThenForEach_shouldStartNoOtherRun_whenTheFirstFails() {
        var started = Collections.synchronizedList(new ArrayList<String>());

        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runFirstThenForEach(List.of("a", "b"), element -> {
            started.add(element);
            throw new IllegalStateException("%s failed".formatted(element));
        })).isInstanceOf(IllegalStateException.class).hasMessage("a failed");
        assertThat(started).containsExactly("a");
    }

    @Test
    void runFirstThenForEach_shouldCancelTheOtherRuns_whenOneOfThemFails() {
        var neverReleased = new CountDownLatch(1);
        var completed = Collections.synchronizedList(new ArrayList<String>());

        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runFirstThenForEach(List.of("a", "b", "c"), element -> {
            if (element.equals("b")) {
                throw new IllegalArgumentException("b failed");
            }
            if (element.equals("c") && isInterruptedWhileAwaiting(neverReleased)) {
                return element;
            }
            completed.add(element);
            return element;
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("b failed");
        assertThat(completed).containsExactly("a");
    }

    @Test
    void runFirstThenForEach_shouldThrowTheErrorOfAFailedRunAsItIs() {
        assertThatThrownBy(() -> TaskContext.capture(budgetManager).runFirstThenForEach(List.of("a"), _ -> {
            throw new StackOverflowError("too deep");
        })).isInstanceOf(StackOverflowError.class).hasMessage("too deep");
    }

    @Test
    void runFirstThenForEach_shouldCancelTheRunsAndKeepTheInterrupt_whenTheCallerIsInterruptedWhileItWaits() throws Exception {
        var context = TaskContext.capture(budgetManager);
        var started = new CountDownLatch(1);
        var failure = new AtomicReference<RuntimeException>();
        var keptInterrupt = new AtomicBoolean();
        var runInterrupted = new AtomicBoolean();

        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var caller = executor.submit(() -> {
                try {
                    context.runFirstThenForEach(List.of("a"), element -> {
                        started.countDown();
                        runInterrupted.set(isInterruptedWhileAwaiting(new CountDownLatch(1)));
                        return element;
                    });
                } catch (IllegalStateException e) {
                    failure.set(e);
                    keptInterrupt.set(Thread.currentThread().isInterrupted());
                }
            });
            assertThat(started.await(10, SECONDS)).isTrue();
            caller.cancel(true);
        }

        assertThat(failure.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("Interrupted while waiting for 1 run");
        assertThat(keptInterrupt).isTrue();
        assertThat(runInterrupted).isTrue();
    }

    @Test
    void wrap_shouldRecordTheUsageOfTheWorkOnTheTask_whenAnotherTaskIsCurrentOnTheOtherThread() throws Exception {
        var context = budgetManager.callInTask("bound-task", () -> TaskContext.capture(budgetManager));
        budgetManager.beginTask("other-task");

        onVirtualThread(context.wrap(() -> budgetManager.consumeTokens(oneRequest())));

        assertThat(budgetManager.releaseTask("bound-task")).extracting(TokenUsageRecord::requests).containsExactly(1);
        assertThat(budgetManager.releaseTask("other-task")).isEmpty();
    }

    @Test
    void wrap_shouldReportTheActivityOfTheWorkToTheTask() throws Exception {
        var reported = Collections.synchronizedList(new ArrayList<String>());
        var context = ActivityTools.callReportingTo(reported::add, () -> TaskContext.capture(budgetManager));

        onVirtualThread(context.wrap(() -> {
            new ActivityTools().reportActivity("Reviewing focus area: testability");
            return null;
        }));

        assertThat(reported).containsExactly("Reviewing focus area: testability");
    }

    @Test
    void wrap_shouldRestoreTheLogFieldsOfTheCallingThread_afterTheWork() throws Exception {
        var context = TaskContext.capture(budgetManager);
        MDC.put(TASK_ID, "task-2");

        var taskIdDuringTheWork = context.wrap(() -> MDC.get(TASK_ID)).call();

        assertThat(taskIdDuringTheWork).isEqualTo("task-1");
        assertThat(MDC.get(TASK_ID)).isEqualTo("task-2");
    }

    @Test
    void wrap_shouldLeaveNoLogFieldsBehind_whenTheCallingThreadHadNone() throws Exception {
        var context = TaskContext.capture(budgetManager);
        MDC.clear();

        context.wrap(() -> MDC.get(TASK_ID)).call();

        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    }

    @Test
    void wrap_shouldPassOnTheCheckedExceptionOfTheWork() {
        var context = TaskContext.capture(budgetManager);

        assertThatThrownBy(() -> onVirtualThread(context.wrap(() -> {
            throw new IOException("Attachment unreadable");
        }))).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(IOException.class).hasRootCauseMessage("Attachment unreadable");
    }

    private static <T> T onVirtualThread(Callable<T> work) throws Exception {
        try (var executor = newVirtualThreadPerTaskExecutor()) {
            return executor.submit(work).get(10, SECONDS);
        }
    }

    // Every run waits until all have started, so the test passes only when they run at the same time.
    private static void awaitQuietly(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // A cancelled run is interrupted; a run that is not waits for the whole timeout and then counts as completed.
    private static boolean isInterruptedWhileAwaiting(CountDownLatch latch) {
        try {
            return !latch.await(10, SECONDS) && Thread.currentThread().isInterrupted();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    private static TokenUsageRecord oneRequest() {
        return new TokenUsageRecord("focused_review", "anthropic", "claude", "claude", "claude", null, 1, 10, 1, 0, 0, 0, 5);
    }
}
