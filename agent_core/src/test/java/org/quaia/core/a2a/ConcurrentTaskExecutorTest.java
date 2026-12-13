// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.quaia.core.a2a.BoundedTaskExecutor.TaskRun;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConcurrentTaskExecutorTest {
    private static final Duration GRACE_PERIOD = Duration.ofSeconds(5);

    private final List<String> events = new CopyOnWriteArrayList<>();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger executorLogger = (Logger) LoggerFactory.getLogger(ConcurrentTaskExecutor.class);
    private final Logger taskRunLogger = (Logger) LoggerFactory.getLogger(BoundedTaskExecutor.class);

    @BeforeEach
    void attachLog() {
        logged.start();
        executorLogger.addAppender(logged);
        taskRunLogger.addAppender(logged);
    }

    @AfterEach
    void detachLog() {
        executorLogger.detachAppender(logged);
        taskRunLogger.detachAppender(logged);
    }

    @Test
    void execute_shouldRunSeveralTasksAtTheSameTime() throws Exception {
        var running = new CountDownLatch(2);
        var bothRan = new AtomicBoolean();
        var executor = executorDoing(GRACE_PERIOD, (_, _) -> {
            running.countDown();
            bothRan.set(await(running));
        });

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> executor.execute(context("task-1"), mock(AgentEmitter.class)));
            var second = threads.submit(() -> executor.execute(context("task-2"), mock(AgentEmitter.class)));
            first.get(5, SECONDS);
            second.get(5, SECONDS);
        }

        assertThat(bothRan).isTrue();
    }

    @Test
    void execute_shouldSubmitANewTaskAndHandItsRunToTheWork() {
        var emitter = mock(AgentEmitter.class);
        var executor = executorDoing(GRACE_PERIOD, (taskEvents, run) -> {
            assertThat(run.taskId()).isEqualTo("task-1");
            taskEvents.complete();
        });

        executor.execute(context("task-1"), emitter);

        verify(emitter).submit();
        verify(emitter).complete();
    }

    @Test
    void cancel_shouldInterruptTheWork_andEndTheTaskAsCanceledOnlyAfterTheWorkEnded() throws Exception {
        var workStarted = new CountDownLatch(1);
        var interruptLeftAfterExecute = new AtomicBoolean(true);
        var executor = executorDoing(GRACE_PERIOD, (_, run) -> {
            workStarted.countDown();
            try {
                new CountDownLatch(1).await(10, SECONDS);
            } catch (InterruptedException _) {
                events.add("work interrupted");
            }
            events.add("work ended, cancelled: %s".formatted(run.endWork()));
        });
        var cancelEmitter = mock(AgentEmitter.class);
        doAnswer(_ -> events.add("canceled")).when(cancelEmitter).cancel();

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var execution = threads.submit(() -> {
                executor.execute(context("task-1"), mock(AgentEmitter.class));
                interruptLeftAfterExecute.set(Thread.currentThread().isInterrupted());
            });
            assertThat(workStarted.await(5, SECONDS)).isTrue();

            executor.cancel(context("task-1"), cancelEmitter);

            execution.get(5, SECONDS);
        }

        assertThat(events).containsExactly("work interrupted", "work ended, cancelled: true", "canceled");
        assertThat(interruptLeftAfterExecute).as("the pooled thread must not keep the cancel's interrupt").isFalse();
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage).contains("Task task-1 was canceled.");
    }

    @Test
    void cancel_shouldEndTheTaskAsCanceled_whenTheWorkOutlastsTheGracePeriod() throws Exception {
        var workStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = executorDoing(Duration.ofMillis(100), (_, _) -> {
            workStarted.countDown();
            awaitUninterruptibly(release);
        });
        var cancelEmitter = mock(AgentEmitter.class);

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var execution = threads.submit(() -> executor.execute(context("task-1"), mock(AgentEmitter.class)));
            assertThat(workStarted.await(5, SECONDS)).isTrue();

            executor.cancel(context("task-1"), cancelEmitter);

            verify(cancelEmitter).cancel();
            release.countDown();
            execution.get(5, SECONDS);
        }
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                .contains("Task task-1 did not finish within PT0.1S after its cancel; ending it as canceled anyway");
    }

    @Test
    void cancel_shouldEndTheTaskAsCanceledAtOnce_whenTheGracePeriodIsZero() throws Exception {
        var workStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = executorDoing(Duration.ZERO, (_, _) -> {
            workStarted.countDown();
            awaitUninterruptibly(release);
        });
        var cancelEmitter = mock(AgentEmitter.class);

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var execution = threads.submit(() -> executor.execute(context("task-1"), mock(AgentEmitter.class)));
            assertThat(workStarted.await(5, SECONDS)).isTrue();

            executor.cancel(context("task-1"), cancelEmitter);

            verify(cancelEmitter).cancel();
            release.countDown();
            execution.get(5, SECONDS);
        }
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(line -> line.contains("did not finish"));
    }

    @Test
    void cancel_shouldReject_whenNoTaskRuns() {
        var executor = executorDoing(GRACE_PERIOD, (_, _) -> {
        });
        var emitter = mock(AgentEmitter.class);

        assertThatThrownBy(() -> executor.cancel(context("task-1"), emitter)).isInstanceOf(TaskNotCancelableError.class);
        verify(emitter, never()).cancel();
    }

    @Test
    void cancel_shouldReject_whenTheTaskEndedItsWork() throws Exception {
        var workEnded = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = executorDoing(GRACE_PERIOD, (_, run) -> {
            run.endWork();
            workEnded.countDown();
            awaitUninterruptibly(release);
        });
        var cancelEmitter = mock(AgentEmitter.class);

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var execution = threads.submit(() -> executor.execute(context("task-1"), mock(AgentEmitter.class)));
            assertThat(workEnded.await(5, SECONDS)).isTrue();

            assertThatThrownBy(() -> executor.cancel(context("task-1"), cancelEmitter)).isInstanceOf(TaskNotCancelableError.class);

            release.countDown();
            execution.get(5, SECONDS);
        }
        verify(cancelEmitter, never()).cancel();
    }

    @Test
    void cancel_shouldReject_afterTheTaskEnded() {
        var executor = executorDoing(GRACE_PERIOD, (_, _) -> {
        });
        executor.execute(context("task-1"), mock(AgentEmitter.class));

        assertThatThrownBy(() -> executor.cancel(context("task-1"), mock(AgentEmitter.class))).isInstanceOf(TaskNotCancelableError.class);
    }

    private static RequestContext context(String taskId) {
        var context = mock(RequestContext.class);
        when(context.getTaskId()).thenReturn(taskId);
        return context;
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(5, SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        var interrupted = false;
        while (true) {
            try {
                latch.await(10, SECONDS);
                break;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static ConcurrentTaskExecutor executorDoing(Duration gracePeriod, Work work) {
        return new ConcurrentTaskExecutor(gracePeriod) {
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
