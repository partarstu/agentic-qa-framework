// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ScheduledExecutorService;

import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.orchestrator.dashboard.DashboardStateStore.KIND;
import static org.quaia.orchestrator.dashboard.DashboardStateStore.PAYLOAD;
import static org.quaia.orchestrator.dashboard.DashboardStateStore.STORED_AT;
import static org.quaia.orchestrator.dashboard.DashboardStateStore.throwIfInterrupted;

/**
 * Restores the persisted dashboard state at the start and keeps the store within its retention: a periodic task prunes the expired
 * records and retries a restore that failed, until the orchestrator stops.
 */
@Singleton
public final class DashboardStateMaintenance implements AutoCloseable {
    static final String INTERRUPTED_TASK_ERROR = "Task was interrupted by an orchestrator restart.";
    private static final Logger LOG = LoggerFactory.getLogger(DashboardStateMaintenance.class);
    private static final String MAINTENANCE_LOOP = "dashboard state maintenance";

    private final DashboardStateStore store;
    private final TaskHistory taskHistory;
    private final ErrorHistory errorHistory;
    private final DashboardLogBuffer logBuffer;
    private final Duration interval;
    private final ScheduledExecutorService scheduler =
            newSingleThreadScheduledExecutor(Thread.ofVirtual().name("dashboard-state-maintenance").factory());
    // Set at the start, then read and written only by the scheduler's thread.
    private boolean isRestored;

    @Inject
    DashboardStateMaintenance(@NotNull OrchestratorConfig config, @NotNull DashboardStateStore store, @NotNull TaskHistory taskHistory,
                              @NotNull ErrorHistory errorHistory, @NotNull DashboardLogBuffer logBuffer) {
        this(store, taskHistory, errorHistory, logBuffer, config.getDashboardMaintenanceInterval());
    }

    DashboardStateMaintenance(@NotNull DashboardStateStore store, @NotNull TaskHistory taskHistory, @NotNull ErrorHistory errorHistory,
                              @NotNull DashboardLogBuffer logBuffer, @NotNull Duration interval) {
        this.store = store;
        this.taskHistory = taskHistory;
        this.errorHistory = errorHistory;
        this.logBuffer = logBuffer;
        this.interval = interval;
    }

    /** With persistence enabled, restores the persisted state, then starts the store's writer and the periodic maintenance. */
    public void start() {
        if (!store.isEnabled()) {
            return;
        }
        isRestored = restore();
        store.startWriter();
        scheduler.scheduleWithFixedDelay(this::maintain, 0, interval.toNanos(), NANOSECONDS);
    }

    /** Stops the periodic maintenance. */
    @Override
    public void close() {
        scheduler.shutdownNow();
        scheduler.close();
    }

    /**
     * Restores the stored records within their kind's retention into the histories and the log buffer, a task that was still running
     * marked as failed by the restart and persisted again.
     *
     * @return whether the stored records could be read
     */
    boolean restore() {
        List<JsonNode> stored;
        try {
            stored = store.storedRecords();
        } catch (RuntimeException e) {
            throwIfInterrupted(e);
            LOG.error("Dashboard-state rehydration failed; the maintenance loop retries it.", e);
            return false;
        }
        var cutoffs = store.retentionCutoffs();
        var tasks = new ArrayList<TaskRecord>();
        var errors = new ArrayList<ErrorRecord>();
        var logs = new ArrayList<LogEntry>();
        for (var record : stored) {
            var kind = record.path(KIND).isTextual() ? RecordKind.ofStoredName(record.path(KIND).textValue()).orElse(null) : null;
            var payload = record.path(PAYLOAD);
            if (kind == null || !payload.isObject() || isExpired(record.path(STORED_AT), cutoffs.get(kind))) {
                continue;
            }
            var json = payload.toString();
            try {
                switch (kind) {
                    case TASK -> tasks.add(fromJson(json, TaskRecord.class));
                    case ERROR -> errors.add(fromJson(json, ErrorRecord.class));
                    case LOG -> logs.add(fromJson(json, LogEntry.class));
                }
            } catch (IllegalArgumentException _) {
                LOG.warn("Ignoring a malformed persisted {} record.", kind.storedName());
            }
        }
        taskHistory.restore(failingInterruptedTasks(tasks));
        errorHistory.restore(errors);
        logBuffer.restore(logs);
        LOG.info("Restored {} task(s), {} error(s) and {} log line(s) of dashboard state.", tasks.size(), errors.size(), logs.size());
        return true;
    }

    // A tick that throws ends the periodic maintenance, since the scheduler runs no further tick after it.
    private void maintain() {
        try {
            store.prune();
            if (!isRestored) {
                isRestored = restore();
            }
        } catch (CancellationException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (RuntimeException | Error e) {
            LOG.error("The {} loop stopped; persistence is off until the next restart.", MAINTENANCE_LOOP, e);
            throw e;
        }
    }

    private List<TaskRecord> failingInterruptedTasks(List<TaskRecord> tasks) {
        var restored = new ArrayList<TaskRecord>(tasks.size());
        for (var task : tasks) {
            if (task.status() == TaskStatus.RUNNING) {
                var failed = task.withOutcome(TaskStatus.FAILED, store.now(), INTERRUPTED_TASK_ERROR);
                store.enqueue(RecordKind.TASK, failed.taskId(), failed);
                restored.add(failed);
            } else {
                restored.add(task);
            }
        }
        return restored;
    }

    private static boolean isExpired(JsonNode storedAt, Instant cutoff) {
        if (!storedAt.isTextual()) {
            return true;
        }
        try {
            return OffsetDateTime.parse(storedAt.textValue(), ISO_OFFSET_DATE_TIME).toInstant().isBefore(cutoff);
        } catch (DateTimeParseException _) {
            return true;
        }
    }
}
