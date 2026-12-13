// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentInterface;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncOutcome;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.dashboard.DashboardService.AgentCapabilitiesView;
import org.quaia.orchestrator.dashboard.DashboardService.SyncOutcomeView;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.a2a.AgentCardProducer.TASK_CAPACITY_EXTENSION_URI;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;

class DashboardServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant START = Instant.parse("2026-11-17T08:00:00.250Z");

    private final DashboardStateStore stateStore = mock(DashboardStateStore.class);
    private final AgentRegistry registry = new AgentRegistry();
    private final TaskHistory tasks = new TaskHistory(stateStore);
    private final ErrorHistory errors = new ErrorHistory(stateStore);
    private final DashboardLogBuffer logBuffer = new DashboardLogBuffer(stateStore);
    private final SyncOutcomeStore syncOutcomes = mock(SyncOutcomeStore.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(START);
    private DashboardService service = service(DashboardService.SYNC_STATUS_WAIT);

    @AfterEach
    void closeService() {
        service.close();
    }

    private DashboardService service(Duration syncStatusWait) {
        var config = new OrchestratorConfig(environment(Map.of("MODEL_NAME", "anthropic:claude-haiku-5-5", "ORCHESTRATOR_VERSION", "3.4.5",
                "RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", "3600")));
        return new DashboardService(config, registry, tasks, errors, logBuffer, syncOutcomes, now::get, syncStatusWait);
    }

    private static AgentCard card(String name, List<AgentExtension> extensions) {
        return AgentCard.builder()
                .name(name)
                .description("Model: test")
                .version("2.5")
                .capabilities(AgentCapabilities.builder().streaming(true).extensions(extensions).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://agent-host:8007")))
                .build();
    }

    private static TaskRecord task(String taskId, String agentId, TaskStatus status, @Nullable AgentUsage usage,
                                   @Nullable List<String> logs) {
        return new TaskRecord(taskId, agentId, "Agent", "task %s".formatted(taskId), status, START, null, null, logs, null, usage);
    }

    private static AgentUsage usage(int totalTokens, @Nullable Double costUsd) {
        return new AgentUsage("model", totalTokens, 0, totalTokens, 0, 1, 0, costUsd, List.of());
    }

    @Test
    void summary_shouldCountTheAgentsTasksAndErrors_andSumTheTokensAndTheKnownCosts() {
        var available = registry.registerOrRefresh("http://a:1", card("A", List.of()));
        var busy = registry.registerOrRefresh("http://b:1", card("B", List.of()));
        var broken = registry.registerOrRefresh("http://c:1", card("C", List.of()));
        registry.updateStatus(busy, BUSY);
        registry.updateStatus(broken, BROKEN);
        tasks.add(task("t1", available, TaskStatus.COMPLETED, usage(1000, 0.01), null));
        tasks.add(task("t2", available, TaskStatus.COMPLETED, usage(500, 0.005), null));
        tasks.add(task("t3", available, TaskStatus.RUNNING, usage(200, null), null));
        tasks.add(task("t4", available, TaskStatus.FAILED, null, null));
        tasks.add(task("t5", available, TaskStatus.CANCELLED, null, null));
        errors.add(new ErrorRecord("e1", START, "boom", null, null, null));
        now.set(START.plus(Duration.ofMillis(90_999)));

        var summary = service.summary();

        assertThat(summary).isEqualTo(new DashboardService.Summary(3, 1, 1, 1, 1, 2, 1, 5, 1, 1700, 0.015,
                "2026-11-17T08:00:00.250000+00:00", 90, "2026-11-17T08:01:31.249000+00:00", "anthropic:claude-haiku-5-5", "3.4.5"));
    }

    @Test
    void summary_shouldGiveNoCost_whenNoTaskIsPriced() {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, usage(200, null), null));

        var summary = service.summary();

        assertThat(summary.tokensTotal()).isEqualTo(200);
        assertThat(summary.costUsdTotal()).isNull();
    }

    // The expected values are those of round(cost, 4) on the cost's double value.
    @ParameterizedTest
    @CsvSource({"0.12345, 0.1235", "1.00005, 1.0001", "0.00015, 0.0001", "0.00025, 0.0003", "2.675, 2.675"})
    void summary_shouldRoundTheCostToFourDecimals_halfToEvenOnItsBinaryValue(double cost, double rounded) {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, usage(1, cost), null));

        assertThat(service.summary().costUsdTotal()).isEqualTo(rounded);
    }

    @Test
    void agents_shouldListEveryAgentWithItsCard_statusRunningTasksAndCapacity() throws Exception {
        var capacity = new AgentExtension("", Map.of("capacity", 4), false, TASK_CAPACITY_EXTENSION_URI);
        var agentId = registry.registerOrRefresh("http://agent-host:8007", card("Release Notes Agent", List.of(capacity)));
        for (var taskId : List.of("t1", "t2")) {
            tasks.add(task(taskId, agentId, TaskStatus.RUNNING, null, null));
            registry.reserveTask(agentId, taskId);
        }
        registry.reserveTask(agentId, "t-unknown");

        var agent = service.agents().getFirst();

        assertThat(agent.id()).isEqualTo(agentId);
        assertThat(agent.name()).isEqualTo("Release Notes Agent");
        assertThat(agent.version()).isEqualTo("2.5");
        assertThat(agent.description()).isEqualTo("Model: test");
        assertThat(agent.url()).isEqualTo("http://agent-host:8007");
        assertThat(agent.status()).isEqualTo(AVAILABLE);
        assertThat(agent.runningTasks()).containsExactly(
                new DashboardService.RunningTaskView("t1", "task t1", "2026-11-17T08:00:00.250000+00:00"),
                new DashboardService.RunningTaskView("t2", "task t2", "2026-11-17T08:00:00.250000+00:00"));
        assertThat(agent.taskCapacity()).isEqualTo(4);
        assertThat(agent.brokenReason()).isNull();
        assertThat(agent.stuckTaskId()).isNull();
        assertThat(agent.capabilities()).isEqualTo(new AgentCapabilitiesView(true, false));
        assertThat(JSON.readTree(JsonMappers.toJson(agent.capabilities())))
                .isEqualTo(JSON.readTree("{\"streaming\": true, \"pushNotifications\": false}"));
    }

    @Test
    void agents_shouldNameTheBrokenReasonAndTheStuckTask_ofABrokenAgent() {
        var agentId = registry.registerOrRefresh("http://agent-host:8007", card("Agent", List.of()));
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "t9");

        var agent = service.agents().getFirst();

        assertThat(agent.status()).isEqualTo(BROKEN);
        assertThat(agent.brokenReason()).isEqualTo(TASK_STUCK);
        assertThat(agent.stuckTaskId()).isEqualTo("t9");
    }

    @Test
    void recentTasks_shouldLeaveOutTheAgentLogs_whichTheStoredTaskKeeps() {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, null, List.of("a log line")));

        var listed = service.recentTasks(50);

        assertThat(listed).singleElement().satisfies(task -> {
            assertThat(JsonMappers.toFields(task)).doesNotContainKey("agentLogs").containsEntry("taskId", "t1");
        });
        assertThat(tasks.byId("t1").orElseThrow().agentLogs()).containsExactly("a log line");
    }

    @ParameterizedTest
    @CsvSource({"2, t5;t4", "0, ''", "-2, t5;t4;t3", "50, t5;t4;t3;t2;t1", "-9, ''"})
    void recentTasks_shouldSliceTheNewestFirst_asALimitOfAnySignDoes(int limit, String expectedIds) {
        for (var taskId : List.of("t1", "t2", "t3", "t4", "t5")) {
            tasks.add(task(taskId, "agent-1", TaskStatus.COMPLETED, null, null));
        }

        var ids = service.recentTasks(limit).stream().map(TaskRecord::taskId).toList();

        assertThat(ids).isEqualTo(expectedIds.isEmpty() ? List.of() : List.of(expectedIds.split(";")));
    }

    @Test
    void recentErrors_shouldGiveTheNewestErrors() {
        errors.add(new ErrorRecord("e1", START, "older", null, null, null));
        errors.add(new ErrorRecord("e2", START.plusSeconds(1), "newer", "t1", "agent-1", "trace"));

        assertThat(service.recentErrors(1)).containsExactly(errors.all().getFirst());
    }

    private static final List<String> TASK_LOGS = List.of("%s\n%s".formatted(logLine("2026-01-06T16:20:32+00:00", "ERROR", "third"),
            logLine("2026-01-06T16:20:30+00:00", "INFO", "first")), "a line without a format");

    @Test
    void logs_shouldPageATasksAgentLogs_newestFirstByTheirTime() {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, null, TASK_LOGS));

        assertThat(idsOf(service.logs(100, 0, null, "t1", null))).containsExactly("t1:1", "t1:2", "t1:3");
        assertThat(idsOf(service.logs(1, 1, null, "t1", "ignored"))).containsExactly("t1:2");
        assertThat(service.logs(100, 0, null, "t1", null).getFirst()).isEqualTo(new LogEntry("t1:1", "2026-01-06T16:20:32+00:00", "ERROR",
                "a.b", "third", "t1", "agent-1", null));
    }

    @Test
    void logs_shouldKeepOnlyTheGivenLevelOfAgentLogs_inAnyCase() {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, null, TASK_LOGS));

        assertThat(idsOf(service.logs(100, 0, "error", "t1", null))).containsExactly("t1:1");
        assertThat(idsOf(service.logs(100, 0, "", "t1", null))).hasSize(3);
    }

    @Test
    void logs_shouldGiveNothing_forAnUnknownTaskOrATaskWithoutLogs() {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, null, List.of()));

        assertThat(service.logs(100, 0, null, "t1", null)).isEmpty();
        assertThat(service.logs(100, 0, null, "unknown", null)).isEmpty();
    }

    @Test
    void logs_shouldGatherTheAgentLogsOfEveryTaskOfTheAgent() {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, null, List.of(logLine("2026-01-06T16:20:30+00:00", "INFO", "one"))));
        tasks.add(task("t2", "agent-2", TaskStatus.COMPLETED, null, List.of(logLine("2026-01-06T16:20:31+00:00", "INFO", "other"))));
        tasks.add(task("t3", "agent-1", TaskStatus.COMPLETED, null, List.of(logLine("2026-01-06T16:20:32+00:00", "INFO", "two"))));
        tasks.add(task("t4", "agent-1", TaskStatus.RUNNING, null, null));

        assertThat(idsOf(service.logs(100, 0, null, null, "agent-1"))).containsExactly("t3:1", "t1:1");
    }

    @Test
    void logs_shouldKeepOnlyTheGivenLevel_ofTheAgentsLogs() {
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, null, TASK_LOGS));

        assertThat(idsOf(service.logs(100, 0, "error", null, "agent-1"))).containsExactly("t1:1");
    }

    @ParameterizedTest
    @NullAndEmptySource
    void logs_shouldPageTheOrchestratorsOwnLines_withoutATaskOrAnAgent(@Nullable String absent) {
        logBuffer.restore(List.of(entry("o1", "2026-01-06T16:20:30", "INFO"), entry("o2", "2026-01-06T16:20:31", "ERROR"),
                entry("o3", "2026-01-06T16:20:32", "INFO")));
        tasks.add(task("t1", "agent-1", TaskStatus.COMPLETED, null, TASK_LOGS));

        assertThat(idsOf(service.logs(2, 0, null, absent, absent))).containsExactly("o3", "o2");
        assertThat(idsOf(service.logs(100, 0, "info", absent, absent))).containsExactly("o3", "o1");
        assertThat(idsOf(service.logs(100, -1, null, absent, absent))).containsExactly("o3", "o2", "o1");
        assertThat(service.logs(100, 3, null, absent, absent)).isEmpty();
    }

    private static LogEntry entry(String id, String timestamp, String level) {
        return new LogEntry(id, timestamp, level, "orchestrator", "message %s".formatted(id), null, null, null);
    }

    private static List<String> idsOf(List<LogEntry> logs) {
        return logs.stream().map(LogEntry::id).toList();
    }

    private static String logLine(String timestamp, String level, String message) {
        return "{\"timestamp\": \"%s\", \"level\": \"%s\", \"logger\": \"a.b\", \"message\": \"%s\"}".formatted(timestamp, level,
                message);
    }

    @Test
    void syncStatus_shouldSortTheOutcomesNewestFirst_andMarkOverdueRunsStale() throws Exception {
        when(syncOutcomes.all()).thenReturn(List.of(
                outcome("completed", "2026-11-17T07:00:00.250000+00:00"),
                outcome("running", "2026-11-17T06:00:00.250000+00:00"),
                outcome("running", "2026-11-17T08:00:00.250000+00:00"),
                outcome("running", "2026-11-17T07:00:00.250000+00:00")));

        var outcomes = service.syncStatus();

        assertThat(outcomes).extracting(outcome -> "%s/%s".formatted(outcome.outcome().status().value(), outcome.stale()))
                .containsExactly("running/false", "completed/false", "running/false", "running/true");
        assertThat(outcomes.getFirst().outcome().scope()).isEqualTo("jira:PROJ");
        assertThat(JSON.readTree(JsonMappers.toJson(outcomes.getFirst()))).isEqualTo(JSON.readTree("""
                {"syncType": "jira", "scope": "jira:PROJ", "status": "running", "processedCount": 1, "message": "m",
                 "startedAt": "2026-11-17T08:00:00.250000+00:00", "updatedAt": "2026-11-17T08:00:00.250000+00:00", "stale": false}"""));
    }

    @Test
    void syncStatus_shouldMarkARunStale_whenItsUpdateTimeIsUnreadable() {
        when(syncOutcomes.all()).thenReturn(List.of(outcome("running", "yesterday"), outcome("completed", "yesterday")));

        assertThat(service.syncStatus()).extracting(SyncOutcomeView::stale).containsExactly(true, false);
    }

    @Test
    void syncStatus_shouldGiveNothing_andLogWhy_whenTheReadFails() {
        when(syncOutcomes.all()).thenThrow(new IllegalStateException("offline"));

        var messages = loggedMessagesOf(DashboardService.class, () -> assertThat(service.syncStatus()).isEmpty());

        assertThat(messages).containsExactly("Unable to load RAG sync outcomes for dashboard.");
    }

    @Test
    void syncStatus_shouldGiveNothing_whileASlowReadGoesOn_andServeItsResultToTheNextCall() throws Exception {
        service.close();
        service = service(Duration.ofMillis(300));
        var release = new CountDownLatch(1);
        var stored = outcome("completed", "2026-11-17T08:00:00.250000+00:00");
        when(syncOutcomes.all()).thenAnswer(_ -> {
            release.await();
            return List.of(stored);
        });

        assertThat(service.syncStatus()).isEmpty();
        assertThat(service.syncStatus()).isEmpty();
        CompletableFuture.runAsync(release::countDown, CompletableFuture.delayedExecutor(50, MILLISECONDS));

        assertThat(service.syncStatus()).extracting(outcome -> outcome.outcome().updatedAt())
                .containsExactly("2026-11-17T08:00:00.250000+00:00");
        verify(syncOutcomes, times(1)).all();
    }

    @Test
    void syncStatus_shouldLogAnError_andRethrowIt() {
        when(syncOutcomes.all()).thenThrow(new OutOfMemoryError("no memory left"));

        var messages = loggedMessagesOf(DashboardService.class,
                () -> assertThatThrownBy(service::syncStatus).isInstanceOf(OutOfMemoryError.class).hasMessage("no memory left"));

        assertThat(messages).containsExactly("Unable to load RAG sync outcomes for dashboard.");
    }

    @Test
    void syncStatusWait_shouldBeThreeSeconds() {
        assertThat(DashboardService.SYNC_STATUS_WAIT).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void syncStatus_shouldReadAgain_onceTheLastReadIsDone() {
        when(syncOutcomes.all()).thenReturn(List.of());

        service.syncStatus();
        service.syncStatus();

        verify(syncOutcomes, times(2)).all();
    }

    @Test
    void syncStatus_shouldThrowACancellation_andKeepTheInterrupt_whenTheCallerIsInterrupted() {
        var release = new CountDownLatch(1);
        when(syncOutcomes.all()).thenAnswer(_ -> {
            release.await();
            return List.of();
        });
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(service::syncStatus).isInstanceOf(CancellationException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
            release.countDown();
        }
    }

    private static SyncOutcome outcome(String status, String updatedAt) {
        return new SyncOutcome("jira", "jira:PROJ", SyncStatus.valueOf(status.toUpperCase(Locale.ROOT)), 1, "m", updatedAt, updatedAt);
    }
}
