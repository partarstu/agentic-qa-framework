// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.TaskDoneEvent;
import org.quaia.orchestrator.dashboard.StreamingHub;
import org.quaia.orchestrator.dashboard.TaskHistory;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;
import static org.quaia.orchestrator.agents.TestAgentCards.card;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.COMPLETED;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.FAILED;

@ExtendWith(MockitoExtension.class)
class TaskEndTest {
    private static final Instant NOW = Instant.parse("2026-11-16T10:00:00Z");

    private final AgentRegistry registry = new AgentRegistry();
    @Mock
    private TaskHistory history;
    @Mock
    private StreamingHub hub;
    @Mock
    private AgentRecovery recovery;
    private TaskEnd taskEnd;

    @BeforeEach
    void setUp() {
        taskEnd = new TaskEnd(history, hub, registry, recovery, () -> NOW);
    }

    @Test
    void finish_shouldRecordTheOutcomeClearTheActivityAndPublishTheEndGloballyAndToTheAgent() {
        taskEnd.finish("task-1", "agent-1", COMPLETED, null);

        InOrder order = inOrder(history, hub);
        order.verify(history).update("task-1", COMPLETED, NOW, null);
        order.verify(history).clearCurrentActivity("task-1");
        var taskDone = new TaskDoneEvent("task-1", "agent-1", COMPLETED, null);
        order.verify(hub).publishGlobal(taskDone);
        order.verify(hub).publishAgent("agent-1", taskDone);
    }

    @Test
    void finish_shouldCarryTheErrorMessage_whenOneIsGiven() {
        taskEnd.finish("task-1", "agent-1", FAILED, "something broke");

        verify(history).update("task-1", FAILED, NOW, "something broke");
        verify(hub).publishGlobal(new TaskDoneEvent("task-1", "agent-1", FAILED, "something broke"));
    }

    @Test
    void breakAgent_shouldMarkTheAgentBrokenWithTheStuckTaskFreeTheSlotAndQueueTheRecovery() {
        var agentId = registry.registerOrRefresh("http://agent-host:8001", card("Executor", "http://agent-host:8001"));
        registry.reserveTask(agentId, "task-1");

        taskEnd.breakAgent(agentId, "task-1", TASK_STUCK, "remote-task-1");

        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new AgentRegistry.BrokenContext(TASK_STUCK, "remote-task-1"));
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        verify(recovery).enqueue(agentId);
    }

    @Test
    void freeSlot_shouldFreeTheTasksSlot() {
        var agentId = registry.registerOrRefresh("http://agent-host:8001", card("Executor", "http://agent-host:8001"));
        registry.reserveTask(agentId, "task-1");

        taskEnd.freeSlot(agentId, "task-1");

        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
    }
}
