// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;
import org.quaia.orchestrator.dashboard.StreamingHub;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.TaskDoneEvent;
import org.quaia.orchestrator.dashboard.TaskHistory;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.InstantSource;

import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;

/** Ends a dispatched task in the task history, on the dashboard and in the registry, and queues the recovery of a broken agent. */
@Singleton
final class TaskEnd {
    private final TaskHistory history;
    private final StreamingHub hub;
    private final AgentRegistry registry;
    private final AgentRecovery recovery;
    private final InstantSource clock;

    @Inject
    TaskEnd(@NotNull TaskHistory history, @NotNull StreamingHub hub, @NotNull AgentRegistry registry, @NotNull AgentRecovery recovery) {
        this(history, hub, registry, recovery, InstantSource.system());
    }

    TaskEnd(TaskHistory history, StreamingHub hub, AgentRegistry registry, AgentRecovery recovery, InstantSource clock) {
        this.history = history;
        this.hub = hub;
        this.registry = registry;
        this.recovery = recovery;
        this.clock = clock;
    }

    /** Records the task's outcome with its end, clears its activity and publishes its end to every dashboard and to the agent's. */
    void finish(@NotNull String taskId, @NotNull String agentId, @NotNull TaskStatus status, @Nullable String errorMessage) {
        history.update(taskId, status, clock.instant(), errorMessage);
        history.clearCurrentActivity(taskId);
        var taskDone = new TaskDoneEvent(taskId, agentId, status, errorMessage);
        hub.publishGlobal(taskDone);
        hub.publishAgent(agentId, taskDone);
    }

    void freeSlot(@NotNull String agentId, @NotNull String taskId) {
        registry.releaseTask(agentId, taskId);
    }

    /** Marks the agent broken for the reason, frees the task's slot and queues the agent's recovery. */
    void breakAgent(@NotNull String agentId, @NotNull String taskId, @NotNull BrokenReason reason, @Nullable String stuckTaskId) {
        registry.updateStatus(agentId, BROKEN, reason, stuckTaskId);
        registry.releaseTask(agentId, taskId);
        recovery.enqueue(agentId);
    }
}
