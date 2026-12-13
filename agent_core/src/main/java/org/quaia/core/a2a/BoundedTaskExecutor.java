// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;

import static java.lang.Thread.currentThread;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;

/**
 * An A2A executor that runs at most a fixed number of tasks at a time, each on the thread that hands it over, a further task waiting for a
 * free slot; a cancel interrupts the running task and ends it as canceled once the task finished or its grace period passed. Thread-safe.
 */
public abstract class BoundedTaskExecutor implements AgentExecutor {
    /** The artifact every agent answers a task with its result in. */
    public static final String RESULT_ARTIFACT = "agentExecutionResult";
    /** The artifact every agent streams the log lines of a task in. */
    public static final String LOGS_ARTIFACT = "logs";
    private static final Logger LOG = LoggerFactory.getLogger(BoundedTaskExecutor.class);

    private final Duration cancelGracePeriod;
    private final Semaphore taskSlots;
    private final Map<String, TaskRun> runningTasks = new ConcurrentHashMap<>();

    /**
     * @param cancelGracePeriod  how long a cancel waits for the interrupted task to finish before it ends the task as canceled, so that
     *                           the events the task still sends precede the terminal event
     * @param maxConcurrentTasks how many tasks may run at the same time, at least one
     */
    protected BoundedTaskExecutor(@NotNull Duration cancelGracePeriod, int maxConcurrentTasks) {
        if (maxConcurrentTasks < 1) {
            throw new IllegalArgumentException("At least one task must be allowed to run, but the limit is %d"
                    .formatted(maxConcurrentTasks));
        }
        this.cancelGracePeriod = cancelGracePeriod;
        this.taskSlots = new Semaphore(maxConcurrentTasks);
    }

    /**
     * Runs the submitted task when its turn has come; the events it sends after a cancel are its own concern, the terminal event of a
     * cancel is sent here.
     */
    protected abstract void executeTask(@NotNull RequestContext context, @NotNull TaskEvents events, @NotNull TaskRun run);

    @Override
    public final void execute(@NotNull RequestContext context, @NotNull AgentEmitter emitter) throws A2AError {
        var events = new TaskEvents(emitter);
        events.submitIfNew(context);
        taskSlots.acquireUninterruptibly();
        var run = new TaskRun(context.getTaskId(), currentThread());
        runningTasks.put(run.taskId(), run);
        try {
            executeTask(context, events, run);
        } catch (Error error) {
            failAfterError(events, run, error);
        } finally {
            runningTasks.remove(run.taskId(), run);
            run.endWork();
            run.markFinished();
            taskSlots.release();
        }
    }

    /** The text of the failed status of a task whose run ended with an error that no exception handler of the task caught. */
    protected @NotNull String errorStatusOf(@NotNull Error error) {
        return "Error during task execution: %s".formatted(errorMessageOf(error));
    }

    // An error such as a missing native library or an exhausted heap must still end the task, or the caller waits for it forever.
    private void failAfterError(TaskEvents events, TaskRun run, Error error) {
        LOG.error("Error during the execution of task {}", run.taskId(), error);
        if (!run.endWork()) {
            events.fail(errorStatusOf(error));
        }
    }

    @Override
    public void cancel(@NotNull RequestContext context, @NotNull AgentEmitter emitter) throws A2AError {
        var task = context.getTask();
        if (task != null && Set.of(TASK_STATE_CANCELED, TASK_STATE_COMPLETED).contains(task.status().state())) {
            throw new TaskNotCancelableError();
        }
        var taskId = context.getTaskId();
        var run = taskId == null ? null : runningTasks.get(taskId);
        if (run != null) {
            run.cancel();
            run.awaitEnd(cancelGracePeriod);
            LOG.info("Task {} was canceled.", taskId);
        } else {
            LOG.warn("No active run found for task {}; canceling it directly", taskId);
        }
        emitter.cancel();
    }

    /** Whether the task that runs on the calling thread was cancelled; false when it runs none. */
    protected boolean isCancelled() {
        var thread = currentThread();
        return runningTasks.values().stream().anyMatch(run -> run.thread == thread && run.isCancelled());
    }

    /**
     * One running A2A task: a cancel interrupts the thread that runs the task as long as its work goes on, and the work's end decides
     * whether the task still sends its result. Thread-safe.
     */
    public static final class TaskRun {
        private final String taskId;
        private final Thread thread;
        private final CountDownLatch finished = new CountDownLatch(1);
        private boolean working = true;
        private boolean cancelled;

        public TaskRun(@NotNull String taskId, @NotNull Thread thread) {
            this.taskId = taskId;
            this.thread = thread;
        }

        public @NotNull String taskId() {
            return taskId;
        }

        public synchronized boolean isCancelled() {
            return cancelled;
        }

        /**
         * Ends the interruptible work; called by the thread that runs the task, whose interrupt by a cancel it clears, so that the task can
         * still send what it owes before it ends.
         *
         * @return whether the task was cancelled
         */
        public synchronized boolean endWork() {
            working = false;
            Thread.interrupted();
            return cancelled;
        }

        /**
         * Marks the task as cancelled and interrupts its thread while its work goes on.
         *
         * @return whether the work still went on, so that the cancel stops the task before it sends its result
         */
        public synchronized boolean cancel() {
            cancelled = true;
            if (working) {
                thread.interrupt();
            }
            return working;
        }

        void markFinished() {
            finished.countDown();
        }

        /** Waits at most the grace period for the cancelled task to finish, so that the events it still sends precede the terminal one. */
        void awaitEnd(@NotNull Duration gracePeriod) {
            if (gracePeriod.isZero()) {
                return;
            }
            try {
                if (!finished.await(gracePeriod.toMillis(), MILLISECONDS)) {
                    LOG.warn("Task {} did not finish within {} after its cancel; ending it as canceled anyway", taskId, gracePeriod);
                }
            } catch (InterruptedException _) {
                currentThread().interrupt();
            }
        }
    }
}
