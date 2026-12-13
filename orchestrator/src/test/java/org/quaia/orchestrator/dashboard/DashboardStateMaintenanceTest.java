// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage.OperationUsage;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static java.time.ZoneOffset.UTC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

class DashboardStateMaintenanceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-16T09:00:00.123456Z");
    private static final Duration SHORT_INTERVAL = Duration.ofMillis(10);
    private static final long WAIT_MILLIS = 5000;

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final OrchestratorConfig config = new OrchestratorConfig(environment(Map.of("DASHBOARD_PERSISTENCE_ENABLED", "true")));
    private final DashboardStateStore store = new DashboardStateStore(config, metadata.mock, Clock.fixed(NOW, UTC),
            DashboardStateStore.MAX_QUEUE_SIZE);
    private final TaskHistory taskHistory = new TaskHistory(store);
    private final ErrorHistory errorHistory = new ErrorHistory(store);
    private final DashboardLogBuffer logBuffer = new DashboardLogBuffer(store);
    private DashboardStateMaintenance maintenance = new DashboardStateMaintenance(store, taskHistory, errorHistory, logBuffer,
            SHORT_INTERVAL);

    @AfterEach
    void stop() {
        maintenance.close();
        store.close();
    }

    @Test
    void restore_shouldRestoreTasksOldestFirst_andFailTheOnesARestartInterrupted_persistingOnlyThose() throws Exception {
        storeRecord("task", "newer", task("newer", "RUNNING", NOW.minusSeconds(60)), NOW.minusSeconds(300));
        storeRecord("task", "older", task("older", "COMPLETED", NOW.minusSeconds(600)), NOW.minusSeconds(300));

        assertThat(maintenance.restore()).isTrue();
        store.startWriter();

        assertThat(taskHistory.all()).extracting(TaskRecord::taskId).containsExactly("newer", "older");
        var interrupted = taskHistory.byId("newer").orElseThrow();
        assertThat(interrupted.status()).isEqualTo(TaskStatus.FAILED);
        assertThat(interrupted.endTime()).isEqualTo(NOW);
        assertThat(interrupted.errorMessage()).isEqualTo("Task was interrupted by an orchestrator restart.");
        assertThat(taskHistory.byId("older").orElseThrow().status()).isEqualTo(TaskStatus.COMPLETED);
        verify(metadata.mock, timeout(WAIT_MILLIS)).write(eq("task-newer"), any());
        metadata.awaitStoredWrites(1, Duration.ofMillis(WAIT_MILLIS));
        verify(metadata.mock, after(200).never()).write(eq("task-older"), any());
        assertThat(metadata.records.get("task-newer").path("payload").path("status").asText()).isEqualTo("FAILED");
    }

    @Test
    void restore_shouldReadEveryStoredFieldOfATaskAndAnError() throws Exception {
        var usage = """
                {"modelName": "anthropic:claude-haiku-5-5", "inputTokens": 120, "outputTokens": 30, "totalTokens": 150,
                 "cacheReadTokens": 20, "requests": 2, "toolCalls": 1, "costUsd": 0.0012,
                 "operations": [{"operation": "review", "modelName": "anthropic:claude-haiku-5-5", "requests": 2,
                                 "uncachedInputTokens": 100, "cacheReadTokens": 20, "cacheWriteTokens": 0, "outputTokens": 30,
                                 "toolCalls": 1, "costUsd": 0.0012}]}""";
        storeRecord("task", "t1", JSON.readTree("""
                {"taskId": "t1", "agentId": "agent-1", "agentName": "Agent 1", "description": "Review KAN-1", "status": "COMPLETED",
                 "startTime": "2026-11-16T08:00:00.500000+00:00", "endTime": "2026-11-16T08:00:02+00:00", "durationMs": 1500,
                 "errorMessage": null, "agentLogs": ["line 1", "line 2"], "currentActivity": "Reading", "tokenUsage": %s}"""
                .formatted(usage)), NOW.minusSeconds(60));
        storeRecord("error", "e1", JSON.readTree("""
                {"errorId": "e1", "timestamp": "2026-11-16T08:30:00+00:00", "message": "Routing failed", "taskId": "t1",
                 "agentId": "agent-1", "tracebackSnippet": "Traceback: boom"}"""), NOW.minusSeconds(60));

        maintenance.restore();

        assertThat(taskHistory.byId("t1")).contains(new TaskRecord("t1", "agent-1", "Agent 1", "Review KAN-1", TaskStatus.COMPLETED,
                Instant.parse("2026-11-16T08:00:00.5Z"), Instant.parse("2026-11-16T08:00:02Z"), null, List.of("line 1", "line 2"),
                "Reading", new AgentUsage("anthropic:claude-haiku-5-5", 120, 30, 150, 20, 2, 1, 0.0012,
                List.of(new OperationUsage("review", "anthropic:claude-haiku-5-5", 2, 100, 20, 0, 30, 1, 0.0012)))));
        assertThat(errorHistory.all()).containsExactly(new ErrorRecord("e1", Instant.parse("2026-11-16T08:30:00Z"), "Routing failed",
                "t1", "agent-1", "Traceback: boom"));
    }

    @Test
    void restore_shouldSkipTheRecordsOlderThanTheirKindsRetention() throws Exception {
        storeLog("fresh", null, NOW.minusSeconds(300));
        storeLog("expired", null, NOW.minus(Duration.ofDays(2)));
        storeRecord("task", "kept", task("kept", "COMPLETED", NOW), NOW.minus(Duration.ofDays(2)));
        storeRecord("task", "expired", task("expired", "COMPLETED", NOW), NOW.minus(Duration.ofDays(8)));

        maintenance.restore();

        assertThat(taskHistory.all()).extracting(TaskRecord::taskId).containsExactly("kept");
        assertThat(logBuffer.page(10, 0, null)).singleElement().satisfies(entry -> {
            assertThat(entry.message()).isEqualTo("fresh");
            assertThat(entry.agentName()).isEqualTo("Agent 1");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"yesterday", "", "2026-11-16T09:00:00.123456"})
    void restore_shouldTakeAnUnreadableOrMissingStoredAtOrOneWithoutAnOffsetForExpired(String storedAt) throws Exception {
        var record = storedRecord("log", null, log("unreadable time", null), NOW);
        record.put("storedAt", storedAt);
        metadata.store("log-unreadable", fieldsOf(record));
        var missing = storedRecord("log", null, log("no time", null), NOW);
        missing.remove("storedAt");
        metadata.store("log-missing", fieldsOf(missing));
        var numeric = storedRecord("log", null, log("numeric time", null), NOW);
        numeric.put("storedAt", 1_763_283_600);
        metadata.store("log-numeric", fieldsOf(numeric));

        maintenance.restore();

        assertThat(logBuffer.page(10, 0, null)).isEmpty();
    }

    @Test
    void restore_shouldSkipOtherKindsAndPayloadsThatAreNoObjects_withoutAWarning() throws Exception {
        metadata.store("lock-1", Map.of("kind", "lock", "payload", Map.of("scope", "jira"), "storedAt", "2026-11-16T09:00:00+00:00"));
        metadata.store("task-x", Map.of("kind", "task", "payload", "not an object", "storedAt", "2026-11-16T09:00:00+00:00"));
        metadata.store("odd-kind", Map.of("kind", 7, "payload", Map.of(), "storedAt", "2026-11-16T09:00:00+00:00"));

        var messages = loggedMessagesOf(DashboardStateMaintenance.class, maintenance::restore);

        assertThat(taskHistory.all()).isEmpty();
        assertThat(messages).containsExactly("Restored 0 task(s), 0 error(s) and 0 log line(s) of dashboard state.");
    }

    @ParameterizedTest(name = "{0}: {2}")
    @MethodSource("malformedRecords")
    void restore_shouldIgnoreAMalformedRecordWithAWarning_andRestoreTheOthers(String kind, String payload, String flaw)
            throws Exception {
        var malformed = storedRecord(kind, null, JSON.readTree(payload), NOW);
        metadata.store("%s-malformed".formatted(kind), fieldsOf(malformed));
        storeRecord("task", "valid", task("valid", "COMPLETED", NOW), NOW);

        var messages = loggedMessagesOf(DashboardStateMaintenance.class, maintenance::restore);

        assertThat(messages).startsWith("Ignoring a malformed persisted %s record.".formatted(kind));
        assertThat(taskHistory.all()).extracting(TaskRecord::taskId).containsExactly("valid");
    }

    @Test
    void restore_shouldKeepAPersistedLogLinesId() throws Exception {
        storeLog("persisted with an id", "earlier-process:7", NOW);

        maintenance.restore();

        assertThat(logBuffer.page(10, 0, null)).extracting(LogEntry::id).containsExactly("earlier-process:7");
    }

    @Test
    void restore_shouldRestoreATaskWithoutAnEnd_whenItsStoredEndIsNull() throws Exception {
        var task = task("t1", "COMPLETED", NOW);
        storeRecord("task", "t1", task, NOW);

        maintenance.restore();

        assertThat(taskHistory.byId("t1")).hasValueSatisfying(restored -> assertThat(restored.endTime()).isNull());
    }

    @Test
    void restore_shouldLogTheCountsOfTheRestoredRecords() throws Exception {
        storeRecord("task", "t1", task("t1", "COMPLETED", NOW), NOW);
        storeRecord("task", "t2", task("t2", "RUNNING", NOW), NOW);
        storeRecord("error", "e1", JSON.readTree("""
                {"errorId": "e1", "timestamp": "2026-11-16T08:30:00+00:00", "message": "failed"}"""), NOW);
        storeLog("line", null, NOW);

        var messages = loggedMessagesOf(DashboardStateMaintenance.class, maintenance::restore);

        assertThat(messages).containsExactly("Restored 2 task(s), 1 error(s) and 1 log line(s) of dashboard state.");
        assertThat(errorHistory.all().getFirst().timestamp()).isEqualTo(Instant.parse("2026-11-16T08:30:00Z"));
    }

    @Test
    void restore_shouldReportAFailedRead_andRestoreNothing() {
        doThrow(new IllegalStateException("offline")).when(metadata.mock).list(anyMap());

        var messages = loggedMessagesOf(DashboardStateMaintenance.class, () -> assertThat(maintenance.restore()).isFalse());

        assertThat(messages).containsExactly("Dashboard-state rehydration failed; the maintenance loop retries it.");
    }

    @Test
    void start_shouldDoNothing_whenPersistenceIsDisabled() {
        var disabledStore = new DashboardStateStore(new OrchestratorConfig(environment(Map.of())), metadata.mock, Clock.fixed(NOW, UTC), 10);
        maintenance = new DashboardStateMaintenance(disabledStore, taskHistory, errorHistory, logBuffer, SHORT_INTERVAL);

        maintenance.start();

        verify(metadata.mock, after(200).never()).list(anyMap());
        verify(metadata.mock, never()).ensureCollection();
        disabledStore.close();
    }

    @Test
    @Timeout(10)
    void start_shouldLetTheMaintenanceLoopRetryAFailedRead_afterItsFirstPrune() throws Exception {
        storeRecord("task", "t1", task("t1", "COMPLETED", NOW), NOW);
        doThrow(new IllegalStateException("offline")).doAnswer(_ -> List.copyOf(metadata.records.values()))
                .when(metadata.mock).list(anyMap());

        maintenance.start();

        verify(metadata.mock, timeout(WAIT_MILLIS).times(2)).list(anyMap());
        var calls = inOrder(metadata.mock);
        calls.verify(metadata.mock).list(anyMap());
        calls.verify(metadata.mock).ensureCollection();
        calls.verify(metadata.mock).list(anyMap());
        assertThat(taskHistory.byId("t1")).isPresent();
    }

    @Test
    @Timeout(10)
    void maintenance_shouldPruneOnEveryTick_andReadTheStateOnlyOnce_afterASuccessfulRestore() {
        maintenance.start();

        verify(metadata.mock, timeout(WAIT_MILLIS).atLeast(3)).ensureCollection();
        verify(metadata.mock, times(1)).list(anyMap());
    }

    @Test
    @Timeout(10)
    void maintenance_shouldStopWithItsFailure_whenATickFailsUnexpectedly() {
        doThrow(new IllegalStateException("offline")).doThrow(new OutOfMemoryError("test heap exhausted")).when(metadata.mock)
                .list(anyMap());

        var messages = loggedMessagesOf(DashboardStateMaintenance.class, () -> {
            maintenance.start();
            verify(metadata.mock, timeout(WAIT_MILLIS).times(2)).list(anyMap());
            verify(metadata.mock, after(200).times(1)).ensureCollection();
        });

        assertThat(messages).containsExactly("Dashboard-state rehydration failed; the maintenance loop retries it.",
                "The dashboard state maintenance loop stopped; persistence is off until the next restart.");
    }

    @Test
    @Timeout(10)
    void close_shouldStopTheLoopWhileItWaitsForTheNextTick() {
        maintenance = new DashboardStateMaintenance(store, taskHistory, errorHistory, logBuffer, Duration.ofHours(1));
        maintenance.start();
        verify(metadata.mock, timeout(WAIT_MILLIS)).ensureCollection();

        var messages = loggedMessagesOf(DashboardStateMaintenance.class, maintenance::close);

        assertThat(messages).isEmpty();
        verify(metadata.mock, after(100).times(1)).ensureCollection();
    }

    @Test
    void start_shouldStartTheWriter_soThatTheQueuedRecordsAreWritten() {
        taskHistory.add(TaskRecord.started("t1", "agent-1", "Agent 1", "desc", TaskStatus.RUNNING, NOW));

        maintenance.start();

        verify(metadata.mock, timeout(WAIT_MILLIS)).write(eq("task-t1"), any());
    }

    static Stream<Arguments> malformedRecords() {
        var start = "\"startTime\": \"2026-11-16T08:00:00+00:00\"";
        return Stream.of(
                arguments("task", """
                        {"taskId": "t1", "agentId": "a", "agentName": "A", "status": "COMPLETED", %s}""".formatted(start),
                        "no description"),
                arguments("task", """
                        {"taskId": "t1", "agentId": "a", "agentName": "A", "description": "d", "status": "DONE", %s}"""
                        .formatted(start), "unknown status"),
                arguments("task", """
                        {"taskId": "t1", "agentId": "a", "agentName": "A", "description": "d", "status": "COMPLETED",
                         "startTime": "soon"}""",
                        "unreadable start"),
                arguments("task", """
                        {"taskId": "t1", "agentId": "a", "agentName": "A", "description": "d", "status": "COMPLETED", %s,
                         "agentLogs": "one line"}""".formatted(start), "logs that are no list"),
                arguments("task", """
                        {"taskId": "t1", "agentId": "a", "agentName": null, "description": "d", "status": "COMPLETED", %s}"""
                        .formatted(start), "a null name"),
                arguments("error", "{\"errorId\": \"e1\", \"timestamp\": \"2026-11-16T08:00:00+00:00\"}", "no message"),
                arguments("log", """
                        {"timestamp": "2026-11-16T08:00:00+00:00", "level": "INFO", "logger": "o", "message": "m"}""",
                        "no id"));
    }

    private void storeRecord(String kind, String recordId, JsonNode payload, Instant storedAt) {
        metadata.store("%s-%s".formatted(kind, recordId), fieldsOf(storedRecord(kind, recordId, payload, storedAt)));
    }

    private void storeLog(String message, String id, Instant storedAt) throws Exception {
        metadata.store("log-%s".formatted(message), fieldsOf(storedRecord("log", null, log(message, id), storedAt)));
    }

    private static Map<String, Object> fieldsOf(ObjectNode record) {
        return JSON.convertValue(record, new TypeReference<>() {
        });
    }

    private static ObjectNode storedRecord(String kind, String recordId, JsonNode payload, Instant storedAt) {
        var record = JSON.createObjectNode();
        if (recordId != null) {
            record.put("id", recordId);
        }
        record.set("payload", payload);
        record.put("kind", kind);
        record.put("storedAt", storedAt.toString().replace("Z", "+00:00"));
        return record;
    }

    private static JsonNode task(String taskId, String status, Instant start) throws Exception {
        return JSON.readTree("""
                {"taskId": "%s", "agentId": "agent-1", "agentName": "Agent 1", "description": "Task %s", "status": "%s",
                 "startTime": "%s", "endTime": null}""".formatted(taskId, taskId, status, start.toString().replace("Z", "+00:00")));
    }

    private static JsonNode log(String message, String id) throws Exception {
        var log = (ObjectNode) JSON.readTree("""
                {"timestamp": "2026-11-16T08:59:00+00:00", "level": "INFO", "logger": "orchestrator", "message": "%s",
                 "agentName": "Agent 1"}""".formatted(message));
        log.put("id", id == null ? "earlier-process:%s".formatted(message) : id);
        return log;
    }
}
