// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.mockito.ArgumentCaptor;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage.OperationUsage;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.quaia.core.utils.JsonMappers.toFields;

class TaskHistoryTest {
    private static final Instant START = Instant.parse("2026-11-16T09:00:00Z");

    private final DashboardStateStore stateStore = mock(DashboardStateStore.class);
    private final TaskHistory history = new TaskHistory(stateStore);

    @Test
    void all_shouldGiveTheTasksNewestFirst() {
        history.add(task("t1", START));
        history.add(task("t2", START.plusSeconds(1)));

        assertThat(idsOf(history.all())).containsExactly("t2", "t1");
    }

    @Test
    void add_shouldDropTheOldestTask_andForgetItForEveryLookup_whenTheHistoryIsFull() {
        var smallHistory = new TaskHistory(stateStore, 2);
        smallHistory.add(task("t1", START));
        smallHistory.add(task("t2", START));
        smallHistory.add(task("t3", START));
        clearInvocations(stateStore);

        smallHistory.update("t1", TaskStatus.FAILED, START, "late");

        assertThat(idsOf(smallHistory.all())).containsExactly("t3", "t2");
        assertThat(smallHistory.byId("t1")).isEmpty();
        verifyNoInteractions(stateStore);
    }

    @Test
    void add_shouldPersistTheTaskUnderItsId() {
        var task = task("t1", START);

        history.add(task);

        verify(stateStore).enqueue(RecordKind.TASK, "t1", task);
    }

    @Test
    void update_shouldSetTheStatusEndAndError_andPersistTheTask() {
        history.add(task("t1", START));
        var end = START.plusSeconds(3);

        history.update("t1", TaskStatus.FAILED, end, "agent unreachable");

        var updated = history.byId("t1").orElseThrow();
        assertThat(updated.status()).isEqualTo(TaskStatus.FAILED);
        assertThat(updated.endTime()).isEqualTo(end);
        assertThat(updated.errorMessage()).isEqualTo("agent unreachable");
        verify(stateStore).enqueue(RecordKind.TASK, "t1", updated);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void update_shouldKeepTheEndAndError_whenNoneAreGiven(String errorMessage) {
        var end = START.plusSeconds(3);
        history.add(new TaskRecord("t1", "agent-1", "Agent 1", "desc", TaskStatus.RUNNING, START, end, "first error", null, null, null));

        history.update("t1", TaskStatus.COMPLETED, null, errorMessage);

        var updated = history.byId("t1").orElseThrow();
        assertThat(updated.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(updated.endTime()).isEqualTo(end);
        assertThat(updated.errorMessage()).isEqualTo("first error");
    }

    @Test
    void updateLogsAndUsage_shouldReplaceTheLogsAndSetTheUsage_eachChangePersisted() {
        history.add(task("t1", START));
        var usage = new AgentUsage("model", 10, 5, 15, 0, 1, 0, 0.002, List.of());

        history.updateLogs("t1", List.of("a", "b"));
        history.updateLogs("t1", List.of("c"));
        history.updateUsage("t1", usage);

        var updated = history.byId("t1").orElseThrow();
        assertThat(updated.agentLogs()).containsExactly("c");
        assertThat(updated.tokenUsage()).isEqualTo(usage);
        verify(stateStore, times(4)).enqueue(eq(RecordKind.TASK), eq("t1"), any());
        verify(stateStore).enqueue(RecordKind.TASK, "t1", updated);
    }

    @Test
    void appendLogBatch_shouldStartTheLogs_whenTheTaskHasNone() {
        history.add(task("t1", START));

        history.appendLogBatch("t1", List.of("log line 1", "log line 2"));

        assertThat(history.byId("t1").orElseThrow().agentLogs()).containsExactly("log line 1", "log line 2");
    }

    @Test
    void appendLogBatch_shouldExtendTheExistingLogs_andPersistTheTask() {
        history.add(new TaskRecord("t1", "agent-1", "Agent 1", "desc", TaskStatus.RUNNING, START, null, null, List.of("existing"), null,
                null));

        history.appendLogBatch("t1", List.of("new 1", "new 2"));

        var updated = history.byId("t1").orElseThrow();
        assertThat(updated.agentLogs()).containsExactly("existing", "new 1", "new 2");
        verify(stateStore).enqueue(RecordKind.TASK, "t1", updated);
    }

    @Test
    void currentActivity_shouldBeSetAndCleared_withoutBeingPersisted() {
        history.add(task("t1", START));
        clearInvocations(stateStore);

        history.setCurrentActivity("t1", "Doing X");
        var whileRunning = history.byId("t1").orElseThrow().currentActivity();
        history.clearCurrentActivity("t1");

        assertThat(whileRunning).isEqualTo("Doing X");
        assertThat(history.byId("t1").orElseThrow().currentActivity()).isNull();
        verifyNoInteractions(stateStore);
    }

    @Test
    void mutators_shouldIgnoreAnUnknownTask_withoutPersistingAnything() {
        history.update("unknown", TaskStatus.FAILED, START, "error");
        history.updateLogs("unknown", List.of("line"));
        history.updateUsage("unknown", new AgentUsage("model", 1, 1, 2, 0, 1, 0, null, List.of()));
        history.appendLogBatch("unknown", List.of("line"));
        history.setCurrentActivity("unknown", "text");
        history.clearCurrentActivity("unknown");

        assertThat(history.all()).isEmpty();
        assertThat(history.byId("unknown")).isEmpty();
        verifyNoInteractions(stateStore);
    }

    @Test
    void restore_shouldMergeChronologicallyWithTheLiveTasks_keepingTheLiveRecordOfAKnownTask() {
        var live = task("live", START);
        history.add(live);
        var restored = task("old", START.minusSeconds(3600));
        var staleCopyOfLive = new TaskRecord("live", "agent-1", "Agent 1", "stale", TaskStatus.FAILED, START, null, null, null, null, null);
        clearInvocations(stateStore);

        history.restore(List.of(restored, staleCopyOfLive));

        assertThat(idsOf(history.all())).containsExactly("live", "old");
        assertThat(history.byId("old")).containsSame(restored);
        assertThat(history.byId("live")).containsSame(live);
        verify(stateStore, never()).enqueue(any(), any(), any());
    }

    @Test
    void restore_shouldKeepTheNewestTasks_whenTheMergeExceedsTheHistory() {
        var smallHistory = new TaskHistory(stateStore, 2);
        smallHistory.add(task("live", START));

        smallHistory.restore(List.of(task("newer", START.minusSeconds(10)), task("oldest", START.minusSeconds(30)),
                task("older", START.minusSeconds(20))));

        assertThat(idsOf(smallHistory.all())).containsExactly("live", "newer");
        assertThat(smallHistory.byId("older")).isEmpty();
    }

    @Test
    void all_shouldBeASnapshot_thatLaterChangesDoNotAlter() {
        history.add(task("t1", START));
        var snapshot = history.all();

        history.add(task("t2", START));
        history.update("t1", TaskStatus.COMPLETED, START, null);

        assertThat(snapshot).extracting(TaskRecord::taskId, TaskRecord::status).containsExactly(tuple("t1", TaskStatus.RUNNING));
    }

    @Test
    void persistedRecord_shouldBeTheTaskAfterTheChange() {
        history.add(task("t1", START));
        var persisted = ArgumentCaptor.forClass(TaskRecord.class);

        history.appendLogBatch("t1", List.of("streamed"));

        verify(stateStore, times(2)).enqueue(eq(RecordKind.TASK), eq("t1"), persisted.capture());
        assertThat(persisted.getValue().agentLogs()).containsExactly("streamed");
    }

    private static TaskRecord task(String taskId, Instant start) {
        return TaskRecord.started(taskId, "agent-1", "Agent 1", "desc", TaskStatus.RUNNING, start);
    }

    private static List<String> idsOf(List<TaskRecord> tasks) {
        return tasks.stream().map(TaskRecord::taskId).toList();
    }

    @Nested
    class TaskRecordTests {
        private static final ObjectMapper JSON = new ObjectMapper();
        private static final Instant START = Instant.parse("2026-11-16T09:15:02.123456Z");

        @Test
        void toFields_shouldWriteEveryFieldInTheStoredForm_withTheTimesInIsoFormAndTheDuration() throws Exception {
            var usage = new AgentUsage("anthropic:claude-haiku-5-5", 120, 30, 150, 20, 2, 1, null,
                    List.of(new OperationUsage("select_agent", "anthropic:claude-haiku-5-5", 2, 100, 20, 0, 30, 1, null)));
            var task = new TaskRecord("t1", "agent-1", "Agent 1", "Review KAN-1", TaskStatus.COMPLETED, START,
                    START.plusMillis(1500), "boom", List.of("line 1"), "Fetching data", usage);

            assertThat(JSON.readTree(JsonMappers.toJson(task))).isEqualTo(JSON.readTree("""
                    {"taskId": "t1", "agentId": "agent-1", "agentName": "Agent 1", "description": "Review KAN-1", "status": "COMPLETED",
                     "startTime": "2026-11-16T09:15:02.123456+00:00", "endTime": "2026-11-16T09:15:03.623456+00:00", "durationMs": 1500,
                     "errorMessage": "boom", "agentLogs": ["line 1"], "currentActivity": "Fetching data",
                     "tokenUsage": {"modelName": "anthropic:claude-haiku-5-5", "inputTokens": 120, "outputTokens": 30,
                                     "totalTokens": 150, "cacheReadTokens": 20, "requests": 2, "toolCalls": 1, "costUsd": null,
                                     "operations": [{"operation": "select_agent", "modelName": "anthropic:claude-haiku-5-5", "requests": 2,
                                                     "uncachedInputTokens": 100, "cacheReadTokens": 20, "cacheWriteTokens": 0,
                                                     "outputTokens": 30, "toolCalls": 1, "costUsd": null}]}}"""));
            assertThat(toFields(task).keySet()).containsExactly("taskId", "agentId", "agentName", "description", "status", "startTime",
                    "endTime", "durationMs", "errorMessage", "agentLogs", "currentActivity", "tokenUsage");
        }

        @Test
        void toFields_shouldLeaveOutTheLogsAndWriteNullsForTheOtherFieldsATaskDoesNotHaveYet() throws Exception {
            var task = TaskRecord.started("t1", "agent-1", "Agent 1", "desc", TaskStatus.RUNNING, Instant.parse("2026-11-16T09:15:02Z"));

            assertThat(JSON.<JsonNode>valueToTree(toFields(task))).isEqualTo(JSON.readTree("""
                    {"taskId": "t1", "agentId": "agent-1", "agentName": "Agent 1", "description": "desc", "status": "RUNNING",
                     "startTime": "2026-11-16T09:15:02+00:00", "endTime": null, "durationMs": null, "errorMessage": null,
                     "currentActivity": null, "tokenUsage": null}"""));
        }

        @ParameterizedTest
        @CsvSource({"0, 0", "999999, 0", "1000000, 1", "1999999999, 1999"})
        void durationMs_shouldBeTheWholeMillisecondsFromTheStartToTheEnd(long nanos, long durationMs) {
            var task = new TaskRecord("t1", "agent-1", "Agent 1", "desc", TaskStatus.COMPLETED, START, START.plusNanos(nanos), null, null,
                    null, null);

            assertThat(task.durationMs()).isEqualTo(durationMs);
        }

        @Test
        void agentLogs_shouldBeCopied_soThatTheCallersListCannotChangeTheRecord() {
            var logs = new ArrayList<>(List.of("one"));
            var task = new TaskRecord("t1", "agent-1", "Agent 1", "desc", TaskStatus.RUNNING, START, null, null, logs, null, null);

            logs.add("two");

            assertThat(task.agentLogs()).containsExactly("one");
        }
    }
}
