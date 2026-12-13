// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncOutcome;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.AgentLogParser;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

import static java.math.RoundingMode.HALF_EVEN;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static java.util.Comparator.comparing;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.IsoTimestamps.isoUtc;
import static org.quaia.orchestrator.agents.AgentRegistry.firstInterfaceUrlOf;

/** What the dashboard reads: the summary, the agents, the recent tasks, errors and log lines, and the stored outcome of every sync. */
@Singleton
final class DashboardService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DashboardService.class);
    // Below the dashboard's 5 s request timeout, past which it reports the orchestrator unreachable.
    static final Duration SYNC_STATUS_WAIT = Duration.ofSeconds(3);
    private static final int ORCHESTRATOR_LOG_READ_LIMIT = 100_000;
    private static final int COST_DECIMALS = 4;

    private final OrchestratorConfig config;
    private final AgentRegistry registry;
    private final TaskHistory tasks;
    private final ErrorHistory errors;
    private final DashboardLogBuffer logBuffer;
    private final SyncOutcomeStore syncOutcomes;
    private final InstantSource clock;
    private final Duration syncStatusWait;
    private final Instant startTime;
    private final ExecutorService syncReads = Executors.newVirtualThreadPerTaskExecutor();
    // One read at a time: a read that outlasts the wait goes on, so that the next poll finds it done instead of waiting again.
    private @Nullable CompletableFuture<List<SyncOutcome>> syncRead;

    /** The dashboard's figures; the cost is null while no task is priced. */
    record Summary(int agentsTotal, int agentsAvailable, int agentsBusy, int agentsBroken, int tasksRunning, int tasksCompleted,
                   int tasksFailed, int tasksTotal, int errorsTotal, long tokensTotal, @Nullable Double costUsdTotal,
                   @NotNull String orchestratorStartTime, long uptimeSeconds, @NotNull String currentTime,
                   @NotNull String orchestratorModel, @NotNull String orchestratorVersion) {
    }

    /**
     * A registered agent as the dashboard lists it.
     *
     * @param capabilities the card's streaming and push notification flags, or {@code null} when the card declares none
     */
    record AgentView(@NotNull String id, @NotNull String name, @NotNull String version, @NotNull String description, @Nullable String url,
                     @NotNull AgentStatus status, @Nullable AgentCapabilitiesView capabilities, @NotNull List<RunningTaskView> runningTasks,
                     int taskCapacity, @Nullable BrokenReason brokenReason, @Nullable String stuckTaskId) {
        AgentView {
            runningTasks = List.copyOf(runningTasks);
        }
    }

    /** The capabilities of an agent's card that the dashboard shows. */
    record AgentCapabilitiesView(boolean streaming, boolean pushNotifications) {
        static @Nullable AgentCapabilitiesView of(@Nullable AgentCapabilities capabilities) {
            return capabilities == null ? null : new AgentCapabilitiesView(capabilities.streaming(), capabilities.pushNotifications());
        }
    }

    /** A stored sync outcome as the dashboard lists it, stale when it is a run not updated within the sync job's timeout. */
    record SyncOutcomeView(@JsonUnwrapped @NotNull SyncOutcome outcome, boolean stale) {
    }

    /** A task an agent runs, as the agent list shows it. */
    record RunningTaskView(@NotNull String taskId, @NotNull String description, @NotNull String startTime) {
    }

    @Inject
    DashboardService(@NotNull OrchestratorConfig config, @NotNull AgentRegistry registry, @NotNull TaskHistory tasks,
                     @NotNull ErrorHistory errors, @NotNull DashboardLogBuffer logBuffer, @NotNull MetadataRecords metadataRecords) {
        this(config, registry, tasks, errors, logBuffer, new SyncOutcomeStore(metadataRecords), InstantSource.system(), SYNC_STATUS_WAIT);
    }

    DashboardService(@NotNull OrchestratorConfig config, @NotNull AgentRegistry registry, @NotNull TaskHistory tasks,
                     @NotNull ErrorHistory errors, @NotNull DashboardLogBuffer logBuffer, @NotNull SyncOutcomeStore syncOutcomes,
                     @NotNull InstantSource clock, @NotNull Duration syncStatusWait) {
        this.config = config;
        this.registry = registry;
        this.tasks = tasks;
        this.errors = errors;
        this.logBuffer = logBuffer;
        this.syncOutcomes = syncOutcomes;
        this.clock = clock;
        this.syncStatusWait = syncStatusWait;
        this.startTime = clock.instant();
    }

    @NotNull Summary summary() {
        var cards = registry.allCards();
        int available = 0;
        int busy = 0;
        int broken = 0;
        for (var agentId : cards.keySet()) {
            switch (registry.statusOf(agentId)) {
                case AVAILABLE -> available++;
                case BUSY -> busy++;
                case BROKEN -> broken++;
            }
        }
        var allTasks = tasks.all();
        var now = clock.instant();
        return new Summary(cards.size(), available, busy, broken, count(allTasks, TaskStatus.RUNNING),
                count(allTasks, TaskStatus.COMPLETED), count(allTasks, TaskStatus.FAILED), allTasks.size(), errors.all().size(),
                tokensOf(allTasks), costOf(allTasks), isoUtc(startTime), Duration.between(startTime, now).toSeconds(), isoUtc(now),
                config.getModelName(), config.getAgentVersion());
    }

    @NotNull List<AgentView> agents() {
        var views = new ArrayList<AgentView>();
        for (var entry : registry.allCards().entrySet()) {
            var agentId = entry.getKey();
            var card = entry.getValue();
            var brokenContext = registry.brokenContextOf(agentId);
            var runningTasks = registry.runningTasksOf(agentId).stream()
                    .flatMap(taskId -> tasks.byId(taskId).stream())
                    .map(task -> new RunningTaskView(task.taskId(), task.description(), isoUtc(task.startTime())))
                    .toList();
            views.add(new AgentView(agentId, card.name(), card.version(), card.description(), firstInterfaceUrlOf(card).orElse(null),
                    registry.statusOf(agentId), AgentCapabilitiesView.of(card.capabilities()), runningTasks, registry.capacityOf(agentId),
                    brokenContext.reason(), brokenContext.stuckTaskId()));
        }
        return List.copyOf(views);
    }

    /** The newest tasks without their agent logs: the given number of them, none for 0, and all but that many of the oldest below 0. */
    @NotNull List<TaskRecord> recentTasks(int limit) {
        var allTasks = tasks.all();
        int kept = limit >= 0 ? Math.min(limit, allTasks.size()) : Math.max(0, allTasks.size() + limit);
        return allTasks.subList(0, kept).stream().map(task -> task.withAgentLogs(null)).toList();
    }

    @NotNull List<ErrorRecord> recentErrors(int limit) {
        return errors.recent(limit);
    }

    /**
     * A page of log lines, newest first, by their time: a task's agent logs for a task id, the agent logs of each task of the agent for
     * an agent id, otherwise the orchestrator's own lines; the level, when given, keeps only its lines.
     */
    @NotNull List<LogEntry> logs(int limit, int offset, @Nullable String level, @Nullable String taskId, @Nullable String agentId) {
        List<LogEntry> entries;
        if (isGiven(taskId)) {
            entries = tasks.byId(taskId).filter(DashboardService::hasAgentLogs)
                    .map(task -> AgentLogParser.parse(task.agentLogs(), taskId, task.agentId(), 0))
                    .orElse(List.of());
        } else if (isGiven(agentId)) {
            entries = tasks.all().stream()
                    .filter(task -> task.agentId().equals(agentId) && hasAgentLogs(task))
                    .flatMap(task -> AgentLogParser.parse(task.agentLogs(), task.taskId(), agentId, 0).stream())
                    .toList();
        } else {
            entries = logBuffer.page(ORCHESTRATOR_LOG_READ_LIMIT, 0, level);
        }
        if (isGiven(level) && (isGiven(taskId) || isGiven(agentId))) {
            var wantedLevel = level.toUpperCase(Locale.ROOT);
            entries = entries.stream().filter(entry -> entry.level().equals(wantedLevel)).toList();
        }
        var byTime = entries.stream().sorted(comparing(LogEntry::timestamp)).toList();
        return DashboardLogBuffer.newestFirstPage(byTime, limit, offset);
    }

    /**
     * The stored outcome of every sync, newest first, each marked stale when it is a run not updated within the sync job's timeout; none
     * when the read fails or takes longer than the wait, and a slower read goes on for the next call.
     */
    @NotNull List<SyncOutcomeView> syncStatus() {
        List<SyncOutcome> stored;
        try {
            stored = currentSyncRead().get(syncStatusWait.toNanos(), NANOSECONDS);
        } catch (ExecutionException | TimeoutException e) {
            LOG.warn("Unable to load RAG sync outcomes for dashboard.", e);
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("The read of the RAG sync outcomes was interrupted", e);
        }
        var now = clock.instant();
        var timeout = config.ragSync().jobTaskTimeout();
        return stored.stream()
                .sorted(comparing(SyncOutcome::updatedAt).reversed())
                .map(outcome -> new SyncOutcomeView(outcome, isStale(outcome, now, timeout)))
                .toList();
    }

    @Override
    public void close() {
        syncReads.shutdownNow();
    }

    private synchronized CompletableFuture<List<SyncOutcome>> currentSyncRead() {
        if (syncRead == null || syncRead.isDone()) {
            syncRead = CompletableFuture.supplyAsync(syncOutcomes::all, syncReads);
        }
        return syncRead;
    }

    // A run without a readable update time counts as stale, so that a lost run never shows as running.
    private static boolean isStale(SyncOutcome outcome, Instant now, Duration timeout) {
        if (outcome.status() != SyncStatus.RUNNING) {
            return false;
        }
        try {
            var updated = OffsetDateTime.parse(outcome.updatedAt(), ISO_OFFSET_DATE_TIME).toInstant();
            return Duration.between(updated, now).compareTo(timeout) > 0;
        } catch (DateTimeParseException _) {
            return true;
        }
    }

    private static int count(List<TaskRecord> allTasks, TaskStatus status) {
        return (int) allTasks.stream().filter(task -> task.status() == status).count();
    }

    private static long tokensOf(List<TaskRecord> allTasks) {
        return allTasks.stream().filter(task -> task.tokenUsage() != null).mapToLong(task -> task.tokenUsage().totalTokens()).sum();
    }

    // Summed in the order of the tasks, newest first, and rounded half to even on the sum's exact binary value.
    private static @Nullable Double costOf(List<TaskRecord> allTasks) {
        var costs = allTasks.stream()
                .filter(task -> task.tokenUsage() != null && task.tokenUsage().costUsd() != null)
                .map(task -> task.tokenUsage().costUsd())
                .toList();
        if (costs.isEmpty()) {
            return null;
        }
        double total = 0;
        for (double cost : costs) {
            total += cost;
        }
        return new BigDecimal(total).setScale(COST_DECIMALS, HALF_EVEN).doubleValue();
    }

    private static boolean hasAgentLogs(TaskRecord task) {
        return task.agentLogs() != null && !task.agentLogs().isEmpty();
    }

    private static boolean isGiven(@Nullable String value) {
        return value != null && !value.isEmpty();
    }
}
