// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Arrays;
import java.util.Optional;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorFilter.RangeCondition;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.OrchestratorConfig;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.locks.ReentrantLock;

import static java.time.temporal.ChronoUnit.MICROS;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.IsoTimestamps.isoUtc;

/**
 * Persists the dashboard's task, error and log records as payload-only records behind a bounded queue, which one writer empties in order,
 * so that observability never delays a task; safe for concurrent use.
 */
@Singleton
public final class DashboardStateStore implements AutoCloseable {
    static final int MAX_QUEUE_SIZE = 10_000;
    static final String KIND = "kind";
    static final String PAYLOAD = "payload";
    static final String STORED_AT = "storedAt";
    private static final Logger LOG = LoggerFactory.getLogger(DashboardStateStore.class);
    private static final String ID = "id";
    private static final String WRITER_LOOP = "dashboard state writer";
    private static final ScopedValue<Boolean> REPORTING_OVERFLOW = ScopedValue.newInstance();

    private final boolean isEnabled;
    private final MetadataRecords records;
    private final Clock clock;
    private final Duration logRetention;
    private final Duration historyRetention;
    private final BlockingDeque<PendingRecord> queue;
    private final ReentrantLock enqueueLock = new ReentrantLock();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("dashboard-state-writer").factory());

    @Inject
    DashboardStateStore(@NotNull OrchestratorConfig config) {
        this(config, MetadataRecords.ofCollection(config, config.getDashboardCollectionName()), Clock.systemUTC(), MAX_QUEUE_SIZE);
    }

    DashboardStateStore(@NotNull OrchestratorConfig config, @NotNull MetadataRecords records, @NotNull Clock clock, int queueCapacity) {
        this.isEnabled = config.isDashboardPersistenceEnabled();
        this.records = records;
        this.clock = clock;
        this.logRetention = config.getDashboardLogRetention();
        this.historyRetention = config.getDashboardHistoryRetention();
        this.queue = new LinkedBlockingDeque<>(queueCapacity);
    }

    boolean isEnabled() {
        return isEnabled;
    }

    /**
     * Queues a record of the kind for writing when persistence is enabled; a full queue drops its oldest record with a warning.
     *
     * @param recordId the id the record replaces its earlier versions under, or {@code null} for a record written once under a new id
     * @param record   the dashboard record, stored as its JSON fields
     */
    void enqueue(@NotNull RecordKind kind, @Nullable String recordId, @NotNull Object record) {
        var payload = JsonMappers.toFields(record);
        if (!isEnabled) {
            return;
        }
        var stored = new LinkedHashMap<String, Object>();
        if (recordId != null) {
            stored.put(ID, recordId);
        }
        stored.put(PAYLOAD, payload);
        stored.put(KIND, kind.storedName());
        stored.put(STORED_AT, isoUtc(now()));
        var storedId = "%s-%s".formatted(kind.storedName(), recordId == null ? UUID.randomUUID() : recordId);
        if (addDroppingTheOldest(new PendingRecord(storedId, stored)) && !REPORTING_OVERFLOW.isBound()) {
            // The warning's own log line comes back here through the dashboard log buffer; when it overflows the queue again, its
            // oldest record is dropped without a second warning, which would otherwise repeat without end.
            ScopedValue.where(REPORTING_OVERFLOW, true).run(() -> LOG.warn("Dashboard persistence queue full; dropped oldest record."));
        }
    }

    /** Starts the writer, which writes the queued records in order until the store is closed. */
    void startWriter() {
        writer.execute(this::writeLoop);
    }

    /** Every stored record, the collection created first when it is missing. */
    @NotNull List<JsonNode> storedRecords() {
        return records.list(Map.of());
    }

    /** Deletes the stored records that are older than their kind's retention; a failure is logged, never thrown. */
    void prune() {
        try {
            records.ensureCollection();
            for (var cutoff : retentionCutoffs().entrySet()) {
                var kind = new FieldCondition(KIND, new MatchValue(cutoff.getKey().storedName()));
                records.delete(new VectorFilter(List.of(kind, RangeCondition.before(STORED_AT, cutoff.getValue())), List.of()));
            }
        } catch (RuntimeException e) {
            throwIfInterrupted(e);
            LOG.error("Dashboard-state maintenance could not reach Qdrant.", e);
        }
    }

    /** The oldest time a record of each kind is stored at and still kept. */
    @NotNull Map<RecordKind, Instant> retentionCutoffs() {
        var now = now();
        var cutoffs = new EnumMap<RecordKind, Instant>(RecordKind.class);
        cutoffs.put(RecordKind.LOG, now.minus(logRetention));
        cutoffs.put(RecordKind.TASK, now.minus(historyRetention));
        cutoffs.put(RecordKind.ERROR, now.minus(historyRetention));
        return cutoffs;
    }

    @NotNull Instant now() {
        return Instant.now(clock).truncatedTo(MICROS);
    }

    /** Stops the writer; the records still queued are not written. */
    @Override
    public void close() {
        writer.shutdownNow();
        writer.close();
    }

    /**
     * Throws the cancellation of a failure that the stopping of the store's loops caused, so that it ends the loop without being reported.
     */
    static void throwIfInterrupted(@NotNull RuntimeException failure) {
        if (Thread.currentThread().isInterrupted()) {
            throw cancellationOf("The dashboard state persistence was stopped", failure);
        }
    }

    private boolean addDroppingTheOldest(PendingRecord record) {
        enqueueLock.lock();
        try {
            if (queue.offerLast(record)) {
                return false;
            }
            // Producers hold the lock and the writer only takes records, so the place freed here stays free for this record.
            queue.pollFirst();
            queue.offerLast(record);
            return true;
        } finally {
            enqueueLock.unlock();
        }
    }

    private void writeLoop() {
        try {
            while (true) {
                write(queue.takeFirst());
            }
        } catch (InterruptedException | CancellationException _) {
            Thread.currentThread().interrupt();
        } catch (Error e) {
            LOG.error("The {} loop stopped; persistence is off until the next restart.", WRITER_LOOP, e);
            throw e;
        }
    }

    private void write(PendingRecord record) {
        try {
            records.write(record.recordId(), record.payload());
        } catch (RuntimeException e) {
            throwIfInterrupted(e);
            LOG.error("Dashboard state write failed; continuing without persistence.", e);
        }
    }

    private record PendingRecord(String recordId, Map<String, Object> payload) {
    }

    /** The kinds of dashboard records that are persisted, each under the name its stored records carry. */
    enum RecordKind {
        TASK("task"),
        ERROR("error"),
        LOG("log");

        private final String storedName;

        RecordKind(String storedName) {
            this.storedName = storedName;
        }

        @NotNull String storedName() {
            return storedName;
        }

        static @NotNull Optional<RecordKind> ofStoredName(@NotNull String name) {
            return Arrays.stream(values()).filter(kind -> kind.storedName.equals(name)).findFirst();
        }
    }
}
