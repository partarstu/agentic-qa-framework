// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.Task;
import org.jetbrains.annotations.NotNull;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The SDK's in-memory task store, which keeps every task until it is deleted, extended to delete a final task once its retention has
 * passed, so that the finished tasks of a long-running agent do not fill its heap.
 */
final class ExpiringTaskStore extends InMemoryTaskStore {
    // The SDK removes a task's event queues only while the store still reports the task as final, which takes seconds; no client of
    // these agents reads a task after its stream ended.
    static final Duration FINAL_TASK_RETENTION = Duration.ofMinutes(1);

    private final Clock clock;
    private final Queue<FinalTask> finalTasks = new ConcurrentLinkedQueue<>();

    ExpiringTaskStore(@NotNull Clock clock) {
        this.clock = clock;
    }

    @Override
    public void save(Task task, boolean isReplicated) {
        super.save(task, isReplicated);
        if (task.status().state().isFinal()) {
            finalTasks.add(new FinalTask(task.id(), clock.instant()));
        }
        deleteExpiredTasks();
    }

    private void deleteExpiredTasks() {
        var expiry = clock.instant().minus(FINAL_TASK_RETENTION);
        for (var oldest = finalTasks.peek(); oldest != null && oldest.finishedAt().isBefore(expiry); oldest = finalTasks.peek()) {
            if (finalTasks.remove(oldest)) {
                delete(oldest.taskId());
            }
        }
    }

    private record FinalTask(String taskId, Instant finishedAt) {
    }
}
