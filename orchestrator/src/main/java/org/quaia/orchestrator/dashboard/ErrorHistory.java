// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toUnmodifiableSet;

/** The most recent errors the orchestrator recorded, oldest dropped first, each one persisted; safe for concurrent use. */
@Singleton
public final class ErrorHistory {
    static final int MAX_SIZE = 50;

    private final DashboardStateStore stateStore;
    private final Deque<ErrorRecord> errors = new ArrayDeque<>(MAX_SIZE);

    @Inject
    ErrorHistory(@NotNull DashboardStateStore stateStore) {
        this.stateStore = stateStore;
    }

    public synchronized void add(@NotNull ErrorRecord error) {
        if (errors.size() == MAX_SIZE) {
            errors.removeFirst();
        }
        errors.addLast(error);
        stateStore.enqueue(RecordKind.ERROR, error.errorId(), error);
    }

    /**
     * Merges persisted errors with the ones this process recorded, by their time, keeping the newest; an error this process knows keeps
     * its own record, and nothing is persisted again.
     */
    synchronized void restore(@NotNull List<ErrorRecord> persisted) {
        var knownIds = errors.stream().map(ErrorRecord::errorId).collect(toUnmodifiableSet());
        var merged = new ArrayList<>(persisted.stream().filter(error -> !knownIds.contains(error.errorId())).toList());
        merged.addAll(errors);
        merged.sort(comparing(ErrorRecord::timestamp));
        errors.clear();
        errors.addAll(merged.subList(Math.max(0, merged.size() - MAX_SIZE), merged.size()));
    }

    /** Every recorded error, newest first. */
    public synchronized @NotNull List<ErrorRecord> all() {
        return List.copyOf(errors.reversed());
    }

    /** The newest errors, newest first: the given number of them, all for 0, and all but that many of the oldest for a negative number. */
    public synchronized @NotNull List<ErrorRecord> recent(int limit) {
        var oldestKept = limit > 0 ? Math.max(0L, (long) errors.size() - limit) : Math.min(errors.size(), -(long) limit);
        return errors.stream().skip(oldestKept).toList().reversed();
    }

    /**
     * An error the orchestrator recorded for the dashboard.
     *
     * @param tracebackSnippet the head of the failure's stack trace, or {@code null} when it had no exception
     */
    public record ErrorRecord(@NotNull String errorId, @NotNull Instant timestamp, @NotNull String message, @Nullable String taskId,
                              @Nullable String agentId, @Nullable String tracebackSnippet) {
        public ErrorRecord {
            requireNonNull(errorId, "errorId");
            requireNonNull(timestamp, "timestamp");
            requireNonNull(message, "message");
        }
    }
}
