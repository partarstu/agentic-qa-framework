// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.Message;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.quaia.core.a2a.BoundedTaskExecutor.TaskRun;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BoundedTaskExecutorTest {
    private static final Duration GRACE_PERIOD = Duration.ofSeconds(5);

    @Test
    void execute_shouldRunAsManyTasksAtOnceAsTheLimitAllows_andLetAFurtherOneWaitForAFreeSlot() throws Exception {
        var started = new CopyOnWriteArrayList<String>();
        var threeRunning = new CountDownLatch(3);
        var releases = Map.of("task-1", new CountDownLatch(1), "task-2", new CountDownLatch(1), "task-3", new CountDownLatch(1),
                "task-4", new CountDownLatch(0));
        var executor = executorDoing(3, (_, run) -> {
            started.add(run.taskId());
            threeRunning.countDown();
            await(releases.get(run.taskId()));
        });

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var first = List.of("task-1", "task-2", "task-3").stream()
                    .map(taskId -> threads.submit(() -> executor.execute(context(taskId), mock(AgentEmitter.class))))
                    .toList();
            assertThat(threeRunning.await(5, SECONDS)).isTrue();
            var fourth = threads.submit(() -> executor.execute(context("task-4"), mock(AgentEmitter.class)));
            MILLISECONDS.sleep(200);
            assertThat(started).containsExactlyInAnyOrder("task-1", "task-2", "task-3");

            releases.get("task-2").countDown();
            fourth.get(5, SECONDS);
            assertThat(started).contains("task-4");

            releases.values().forEach(CountDownLatch::countDown);
            for (var execution : first) {
                execution.get(5, SECONDS);
            }
        }
    }

    @Test
    void execute_shouldStartASecondTaskOnlyAfterTheFirstEnded_whenTheLimitIsOne() throws Exception {
        var running = new AtomicInteger();
        var mostRunningAtOnce = new AtomicInteger();
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var executor = executorDoing(1, (_, run) -> {
            mostRunningAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
            if (run.taskId().equals("task-1")) {
                firstStarted.countDown();
                await(releaseFirst);
            }
            running.decrementAndGet();
        });

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> executor.execute(context("task-1"), mock(AgentEmitter.class)));
            assertThat(firstStarted.await(5, SECONDS)).isTrue();
            var second = threads.submit(() -> executor.execute(context("task-2"), mock(AgentEmitter.class)));
            MILLISECONDS.sleep(200);
            assertThat(second).isNotDone();

            releaseFirst.countDown();
            first.get(5, SECONDS);
            second.get(5, SECONDS);
        }

        assertThat(mostRunningAtOnce).hasValue(1);
    }

    @Test
    void cancel_shouldInterruptAndEndOnlyItsOwnTask_whenSeveralRun() throws Exception {
        var bothRunning = new CountDownLatch(2);
        var releaseSecond = new CountDownLatch(1);
        var interrupted = new ConcurrentHashMap<String, Boolean>();
        var executor = executorDoing(2, (_, run) -> {
            bothRunning.countDown();
            var release = run.taskId().equals("task-1") ? new CountDownLatch(1) : releaseSecond;
            try {
                interrupted.put(run.taskId(), !release.await(10, SECONDS));
            } catch (InterruptedException _) {
                interrupted.put(run.taskId(), true);
            }
        });
        var firstCancel = mock(AgentEmitter.class);

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> executor.execute(context("task-1"), mock(AgentEmitter.class)));
            var second = threads.submit(() -> executor.execute(context("task-2"), mock(AgentEmitter.class)));
            assertThat(bothRunning.await(5, SECONDS)).isTrue();

            executor.cancel(context("task-1"), firstCancel);
            first.get(5, SECONDS);
            assertThat(second).isNotDone();
            releaseSecond.countDown();
            second.get(5, SECONDS);
        }

        verify(firstCancel).cancel();
        assertThat(interrupted).containsExactlyInAnyOrderEntriesOf(Map.of("task-1", true, "task-2", false));
    }

    @Test
    void isCancelled_shouldAnswerForTheTaskOfTheCallingThread() throws Exception {
        var bothRunning = new CountDownLatch(2);
        var firstCancelled = new CountDownLatch(1);
        var answers = new ConcurrentHashMap<String, Boolean>();
        var executor = new BoundedTaskExecutor(Duration.ZERO, 2) {
            @Override
            protected void executeTask(@NotNull RequestContext context, @NotNull TaskEvents events, @NotNull TaskRun run) {
                bothRunning.countDown();
                await(bothRunning);
                await(firstCancelled);
                answers.put(run.taskId(), isCancelled());
            }
        };

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> executor.execute(context("task-1"), mock(AgentEmitter.class)));
            var second = threads.submit(() -> executor.execute(context("task-2"), mock(AgentEmitter.class)));
            assertThat(bothRunning.await(5, SECONDS)).isTrue();

            executor.cancel(context("task-1"), mock(AgentEmitter.class));
            firstCancelled.countDown();
            first.get(5, SECONDS);
            second.get(5, SECONDS);
        }

        assertThat(answers).containsExactlyInAnyOrderEntriesOf(Map.of("task-1", true, "task-2", false));
        assertThat(executor.isCancelled()).as("a thread that runs no task").isFalse();
    }

    @Test
    void execute_shouldFailOnlyTheTaskWhoseRunEndedWithAnError_andFreeItsSlot() throws Exception {
        var failingEmitter = mock(AgentEmitter.class);
        var otherEmitter = mock(AgentEmitter.class);
        var executor = executorDoing(1, (events, run) -> {
            if (run.taskId().equals("task-1")) {
                throw new OutOfMemoryError("Java heap space");
            }
            events.complete();
        });

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            threads.submit(() -> executor.execute(context("task-1"), failingEmitter)).get(5, SECONDS);
            threads.submit(() -> executor.execute(context("task-2"), otherEmitter)).get(5, SECONDS);
        }

        verify(failingEmitter).fail(ArgumentMatchers.<Message>any());
        verify(otherEmitter).complete();
        verify(otherEmitter, never()).fail(ArgumentMatchers.<Message>any());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void constructor_shouldReject_whenTheLimitAllowsNoTask(int maxConcurrentTasks) {
        assertThatThrownBy(() -> executorDoing(maxConcurrentTasks, (_, _) -> {
        })).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(String.valueOf(maxConcurrentTasks));
    }

    private static RequestContext context(String taskId) {
        var context = mock(RequestContext.class);
        when(context.getTaskId()).thenReturn(taskId);
        return context;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, SECONDS)) {
                throw new IllegalStateException("The latch was not released in time");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static BoundedTaskExecutor executorDoing(int maxConcurrentTasks, Work work) {
        return new BoundedTaskExecutor(GRACE_PERIOD, maxConcurrentTasks) {
            @Override
            protected void executeTask(@NotNull RequestContext context, @NotNull TaskEvents events, @NotNull TaskRun run) {
                work.accept(events, run);
            }
        };
    }

    @FunctionalInterface
    private interface Work {
        void accept(TaskEvents events, TaskRun run);
    }
}
