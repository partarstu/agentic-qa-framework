// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.UnaryOperator;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY;
import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;

/**
 * The most recent tasks the orchestrator sent, oldest dropped first, each change but the live activity persisted; safe for concurrent use.
 */
@Singleton
public final class TaskHistory {
    static final int MAX_SIZE = 10_000;

    private final DashboardStateStore stateStore;
    private final int maxSize;
    private final SequencedMap<String, TaskRecord> tasks = new LinkedHashMap<>();

    @Inject
    TaskHistory(@NotNull DashboardStateStore stateStore) {
        this(stateStore, MAX_SIZE);
    }

    TaskHistory(@NotNull DashboardStateStore stateStore, int maxSize) {
        this.stateStore = stateStore;
        this.maxSize = maxSize;
    }

    public synchronized void add(@NotNull TaskRecord task) {
        tasks.putLast(task.taskId(), task);
        while (tasks.size() > maxSize) {
            tasks.pollFirstEntry();
        }
        persist(task);
    }

    /** Sets the task's status, and its end and error when they are given. */
    public synchronized void update(@NotNull String taskId, @NotNull TaskStatus status, @Nullable Instant endTime,
                                    @Nullable String errorMessage) {
        replaceAndPersist(taskId, task -> task.withOutcome(status, endTime == null ? task.endTime() : endTime,
                errorMessage == null || errorMessage.isEmpty() ? task.errorMessage() : errorMessage));
    }

    public synchronized void updateLogs(@NotNull String taskId, @NotNull List<String> logs) {
        replaceAndPersist(taskId, task -> task.withAgentLogs(logs));
    }

    public synchronized void updateUsage(@NotNull String taskId, @NotNull AgentUsage usage) {
        replaceAndPersist(taskId, task -> task.withTokenUsage(usage));
    }

    /** Appends a batch of the agent's streamed log lines to the task's logs. */
    public synchronized void appendLogBatch(@NotNull String taskId, @NotNull List<String> lines) {
        replaceAndPersist(taskId, task -> {
            var logs = new ArrayList<String>(task.agentLogs() == null ? List.of() : task.agentLogs());
            logs.addAll(lines);
            return task.withAgentLogs(logs);
        });
    }

    /** Sets the live activity of a running task, which is not persisted. */
    public synchronized void setCurrentActivity(@NotNull String taskId, @NotNull String text) {
        replace(taskId, task -> task.withCurrentActivity(text));
    }

    public synchronized void clearCurrentActivity(@NotNull String taskId) {
        replace(taskId, task -> task.withCurrentActivity(null));
    }

    /** Every task, newest first. */
    public synchronized @NotNull List<TaskRecord> all() {
        return List.copyOf(tasks.sequencedValues().reversed());
    }

    public synchronized @NotNull Optional<TaskRecord> byId(@NotNull String taskId) {
        return Optional.ofNullable(tasks.get(taskId));
    }

    /**
     * Merges persisted tasks with the ones this process recorded, by their start, keeping the newest; a task this process knows keeps its
     * own record, and nothing is persisted again, which would renew its retention.
     */
    synchronized void restore(@NotNull List<TaskRecord> persisted) {
        var merged = new ArrayList<>(persisted.stream().filter(task -> !tasks.containsKey(task.taskId())).toList());
        merged.addAll(tasks.values());
        merged.sort(comparing(TaskRecord::startTime));
        tasks.clear();
        for (var task : merged.subList(Math.max(0, merged.size() - maxSize), merged.size())) {
            tasks.putLast(task.taskId(), task);
        }
    }

    private void replaceAndPersist(String taskId, UnaryOperator<TaskRecord> change) {
        replace(taskId, change).ifPresent(this::persist);
    }

    private Optional<TaskRecord> replace(String taskId, UnaryOperator<TaskRecord> change) {
        var task = tasks.get(taskId);
        if (task == null) {
            return Optional.empty();
        }
        var changed = change.apply(task);
        tasks.put(taskId, changed);
        return Optional.of(changed);
    }

    private void persist(TaskRecord task) {
        stateStore.enqueue(RecordKind.TASK, task.taskId(), task);
    }

    /** The state of a task in the task history. */
    public enum TaskStatus {
        PENDING,
        RUNNING,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    /**
     * A task the orchestrator sent to an agent, as the dashboard's task history shows and stores it.
     *
     * @param agentLogs  the agent's log lines, or {@code null} before any arrived
     * @param tokenUsage the usage the agent reported, or {@code null} before it did
     */
    @JsonPropertyOrder({"taskId", "agentId", "agentName", "description", "status", "startTime", "endTime", "durationMs", "errorMessage",
            "agentLogs", "currentActivity", "tokenUsage"})
    public record TaskRecord(@NotNull String taskId, @NotNull String agentId, @NotNull String agentName, @NotNull String description,
                             @NotNull TaskStatus status, @NotNull Instant startTime, @Nullable Instant endTime,
                             @Nullable String errorMessage, @JsonInclude(NON_NULL) @Nullable List<String> agentLogs,
                             @Nullable String currentActivity, @Nullable AgentUsage tokenUsage) {

        public TaskRecord {
            requireNonNull(taskId, "taskId");
            requireNonNull(agentId, "agentId");
            requireNonNull(agentName, "agentName");
            requireNonNull(description, "description");
            requireNonNull(status, "status");
            requireNonNull(startTime, "startTime");
            agentLogs = agentLogs == null ? null : List.copyOf(agentLogs);
        }

        /** A task without an end, logs, activity or usage yet. */
        public static @NotNull TaskRecord started(@NotNull String taskId, @NotNull String agentId, @NotNull String agentName,
                                                  @NotNull String description, @NotNull TaskStatus status, @NotNull Instant startTime) {
            return new TaskRecord(taskId, agentId, agentName, description, status, startTime, null, null, null, null, null);
        }

        /** The whole milliseconds from the start to the end, or {@code null} without an end. */
        @JsonProperty(access = READ_ONLY)
        public @Nullable Long durationMs() {
            return endTime == null ? null : Duration.between(startTime, endTime).toMillis();
        }

        @NotNull TaskRecord withOutcome(@NotNull TaskStatus newStatus, @Nullable Instant newEndTime, @Nullable String newErrorMessage) {
            return new TaskRecord(taskId, agentId, agentName, description, newStatus, startTime, newEndTime, newErrorMessage, agentLogs,
                    currentActivity, tokenUsage);
        }

        @NotNull TaskRecord withAgentLogs(@Nullable List<String> logs) {
            return new TaskRecord(taskId, agentId, agentName, description, status, startTime, endTime, errorMessage, logs, currentActivity,
                    tokenUsage);
        }

        @NotNull TaskRecord withCurrentActivity(@Nullable String activity) {
            return new TaskRecord(taskId, agentId, agentName, description, status, startTime, endTime, errorMessage, agentLogs, activity,
                    tokenUsage);
        }

        @NotNull TaskRecord withTokenUsage(@NotNull AgentUsage usage) {
            return new TaskRecord(taskId, agentId, agentName, description, status, startTime, endTime, errorMessage, agentLogs,
                    currentActivity, usage);
        }
    }
}
