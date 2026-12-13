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
import org.quaia.core.a2a.BoundedTaskExecutor.TaskRun;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static java.lang.Thread.currentThread;

/**
 * An A2A executor that runs several tasks at the same time, each on the thread that hands it over; a cancel interrupts the task's work and
 * ends it as canceled once the task finished or its grace period passed. Thread-safe.
 */
public abstract class ConcurrentTaskExecutor implements AgentExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(ConcurrentTaskExecutor.class);

    private final Duration cancelGracePeriod;
    private final Map<String, TaskRun> runningTasks = new ConcurrentHashMap<>();

    /**
     * @param cancelGracePeriod how long a cancel waits for the interrupted task to finish before it ends the task as canceled, so that the
     *                          events the task still sends precede the terminal event
     */
    protected ConcurrentTaskExecutor(@NotNull Duration cancelGracePeriod) {
        this.cancelGracePeriod = cancelGracePeriod;
    }

    /**
     * Runs the submitted task, which sends its terminal event only when {@link TaskRun#endWork()} says it was not cancelled; the terminal
     * event of a cancel is sent here.
     */
    protected abstract void executeTask(@NotNull RequestContext context, @NotNull TaskEvents events, @NotNull TaskRun run);

    @Override
    public final void execute(@NotNull RequestContext context, @NotNull AgentEmitter emitter) throws A2AError {
        var events = new TaskEvents(emitter);
        events.submitIfNew(context);
        var taskId = context.getTaskId();
        var run = new TaskRun(taskId, currentThread());
        runningTasks.put(taskId, run);
        try {
            executeTask(context, events, run);
        } finally {
            // Ending the work also clears a cancel's interrupt from the pooled thread.
            run.endWork();
            runningTasks.remove(taskId, run);
            run.markFinished();
        }
    }

    /**
     * Interrupts the task's work and ends the task as canceled.
     *
     * @throws TaskNotCancelableError when the task's work already ended, so that its result is on its way
     */
    @Override
    public final void cancel(@NotNull RequestContext context, @NotNull AgentEmitter emitter) throws A2AError {
        var taskId = context.getTaskId();
        var run = runningTasks.remove(taskId);
        if (run == null || !run.cancel()) {
            throw new TaskNotCancelableError();
        }
        run.awaitEnd(cancelGracePeriod);
        LOG.info("Task {} was canceled.", taskId);
        emitter.cancel();
    }
}
