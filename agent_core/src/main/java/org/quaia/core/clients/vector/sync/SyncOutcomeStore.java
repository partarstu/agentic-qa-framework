// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.utils.IsoTimestamps;
import org.quaia.core.utils.JsonMappers;

import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;

/** The outcome of each scope's most recent sync in the metadata collection, kept for reporting only: a failed write never fails a sync. */
public final class SyncOutcomeStore {
    private static final Logger LOG = LoggerFactory.getLogger(SyncOutcomeStore.class);
    private static final String OUTCOME_KIND = "sync-outcome";
    private static final String STARTED_AT = "startedAt";

    private final ScopedRecords outcomes;
    private final InstantSource clock;

    public SyncOutcomeStore(@NotNull MetadataRecords records) {
        this(records, InstantSource.system());
    }

    SyncOutcomeStore(@NotNull MetadataRecords records, @NotNull InstantSource clock) {
        this.outcomes = new ScopedRecords(records, OUTCOME_KIND);
        this.clock = clock;
    }

    /**
     * Stores the scope's outcome as updated now; a running outcome starts a new run now, any other keeps the start of the stored run.
     *
     * @param syncType the kind of sync, the scope's source when none is given
     */
    public void write(@NotNull SyncScope scope, @NotNull SyncStatus status, @NotNull String message, int processedCount,
                      @Nullable String syncType) {
        var now = IsoTimestamps.isoUtc(clock.instant());
        var recordId = outcomes.recordId(scope);
        try {
            var startedAt = status == SyncStatus.RUNNING ? now : startOfStoredRun(recordId, now);
            var type = syncType == null || syncType.isEmpty() ? scope.source() : syncType;
            var outcome = new SyncOutcome(type, scope.key(), status, processedCount, message, startedAt, now);
            outcomes.write(recordId, scope, Map.of(), outcome);
        } catch (RuntimeException e) {
            LOG.error("Unable to persist sync outcome for {}.", scope, e);
        }
    }

    /** The stored outcome of every scope, a malformed one skipped with a warning; the collection is created first when it is missing. */
    public @NotNull List<SyncOutcome> all() {
        var stored = new ArrayList<SyncOutcome>();
        for (var outcome : outcomes.list()) {
            try {
                stored.add(JsonMappers.fromJson(outcome.toString(), SyncOutcome.class));
            } catch (IllegalArgumentException e) {
                LOG.warn("Ignoring a malformed stored sync outcome: {}", e.getMessage());
            }
        }
        return List.copyOf(stored);
    }

    /** The stored outcome of the scope, if there is one. */
    public @NotNull Optional<SyncOutcome> of(@NotNull SyncScope scope) {
        return outcomes.read(outcomes.recordId(scope), SyncOutcome.class);
    }

    private @Nullable String startOfStoredRun(String recordId, String now) {
        JsonNode startedAt = outcomes.read(recordId).map(stored -> stored.get(STARTED_AT)).orElse(null);
        if (startedAt == null) {
            return now;
        }
        return startedAt.isNull() ? null : startedAt.asText();
    }

    /**
     * The state of a scope's most recent sync as the dashboard shows it, stored per scope.
     *
     * @param scope     the key of the scope, e.g. {@code jira:PROJ}
     * @param startedAt when the run started, as {@link IsoTimestamps#isoUtc}; none when the stored run has no start
     * @param updatedAt when the outcome was written, as {@link IsoTimestamps#isoUtc}
     */
    public record SyncOutcome(@NotNull String syncType, @NotNull String scope, @NotNull SyncStatus status, int processedCount,
                              @NotNull String message, @Nullable String startedAt, @NotNull String updatedAt) {
        /** The longest message an outcome carries. */
        public static final int MAX_MESSAGE_LENGTH = 2000;

        /** Checks a written or stored outcome, whose message defaults to empty. */
        public SyncOutcome {
            requireNonEmpty(syncType, "syncType");
            requireNonEmpty(scope, "scope");
            requireNonNull(status, "status is required");
            if (processedCount < 0) {
                throw new IllegalArgumentException("processedCount %d must not be negative".formatted(processedCount));
            }
            message = requireNonNullElse(message, "");
            requireNonNull(updatedAt, "updatedAt is required");
        }

        private static void requireNonEmpty(@Nullable String value, @NotNull String field) {
            if (requireNonNull(value, "%s is required".formatted(field)).isEmpty()) {
                throw new IllegalArgumentException("%s must not be empty".formatted(field));
            }
        }
    }

    /** The status of a scope's sync, from the run to the stored outcome and the dashboard, written as its value. */
    public enum SyncStatus {
        RUNNING("running"),
        COMPLETED("completed"),
        COMPLETED_WITH_ERRORS("completed_with_errors"),
        FAILED("failed");

        private final String value;

        SyncStatus(@NotNull String value) {
            this.value = value;
        }

        @JsonValue
        public @NotNull String value() {
            return value;
        }

        @Override
        public @NotNull String toString() {
            return value;
        }
    }
}
