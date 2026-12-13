// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorFilter.RangeCondition;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.time.ZoneOffset.UTC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

class DashboardStateStoreTest {
    private static final Instant NOW = Instant.parse("2026-11-16T09:00:00.123456Z");
    private static final Clock CLOCK = Clock.fixed(NOW, UTC);
    private static final String STORED_NOW = "2026-11-16T09:00:00.123456+00:00";
    private static final String QUEUE_FULL = "Dashboard persistence queue full; dropped oldest record.";
    private static final long WAIT_MILLIS = 5000;

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private DashboardStateStore store = store(enabled(), DashboardStateStore.MAX_QUEUE_SIZE);

    @AfterEach
    void closeStore() {
        store.close();
    }

    @Test
    void enqueue_shouldWritePayloadOnlyRecordsOfTheKind_underTheKindAndTheRecordId() throws InterruptedException {
        store.enqueue(RecordKind.TASK, "t1", Map.of("taskId", "t1"));
        store.enqueue(RecordKind.ERROR, "e1", Map.of("errorId", "e1"));

        store.startWriter();

        verify(metadata.mock, timeout(WAIT_MILLIS).times(2)).write(anyString(), any());
        metadata.awaitStoredWrites(2, Duration.ofMillis(WAIT_MILLIS));
        assertThat(fieldNamesOf(metadata.records.get("task-t1"))).containsExactly("id", "payload", "kind", "storedAt");
        assertThat(metadata.records.get("task-t1").path("id").asText()).isEqualTo("t1");
        assertThat(metadata.records.get("task-t1").path("payload").path("taskId").asText()).isEqualTo("t1");
        assertThat(metadata.records.get("task-t1").path("kind").asText()).isEqualTo("task");
        assertThat(metadata.records.get("task-t1").path("storedAt").asText()).isEqualTo(STORED_NOW);
        assertThat(metadata.records.get("error-e1").path("kind").asText()).isEqualTo("error");
    }

    @Test
    void enqueue_shouldWriteEachLogLineOnce_underANewIdAndWithoutAnIdField() throws InterruptedException {
        store.enqueue(RecordKind.LOG, null, Map.of("message", "one"));
        store.enqueue(RecordKind.LOG, null, Map.of("message", "one"));

        store.startWriter();

        verify(metadata.mock, timeout(WAIT_MILLIS).times(2)).write(anyString(), any());
        metadata.awaitStoredWrites(2, Duration.ofMillis(WAIT_MILLIS));
        assertThat(metadata.records.keySet()).hasSize(2).allMatch(id -> id.matches("log-[0-9a-f-]{36}"));
        assertThat(metadata.records.values()).allSatisfy(record -> {
            assertThat(fieldNamesOf(record)).containsExactly("payload", "kind", "storedAt");
            assertThat(record.path("kind").asText()).isEqualTo("log");
        });
    }

    @Test
    void enqueue_shouldQueueNothing_whenPersistenceIsDisabled() {
        store = store(new OrchestratorConfig(environment(Map.of("DASHBOARD_PERSISTENCE_ENABLED", "false"))), DashboardStateStore.MAX_QUEUE_SIZE);

        store.enqueue(RecordKind.TASK, "t1", Map.of("taskId", "t1"));
        store.startWriter();

        verify(metadata.mock, after(200).never()).write(anyString(), any());
    }

    @Test
    void writer_shouldWriteTheRecordsInTheOrderTheyWereQueued() {
        for (var taskId : List.of("t1", "t2", "t3")) {
            store.enqueue(RecordKind.TASK, taskId, Map.of("taskId", taskId));
        }

        store.startWriter();

        var writes = inOrder(metadata.mock);
        writes.verify(metadata.mock, timeout(WAIT_MILLIS)).write(eq("task-t1"), any());
        writes.verify(metadata.mock, timeout(WAIT_MILLIS)).write(eq("task-t2"), any());
        writes.verify(metadata.mock, timeout(WAIT_MILLIS)).write(eq("task-t3"), any());
    }

    @Test
    void enqueue_shouldDropTheOldestRecordWithAWarning_whenTheQueueIsFull() throws InterruptedException {
        store = store(enabled(), 2);

        var messages = loggedMessagesOf(DashboardStateStore.class, () -> {
            for (var taskId : List.of("t1", "t2", "t3")) {
                store.enqueue(RecordKind.TASK, taskId, Map.of("taskId", taskId));
            }
        });
        store.startWriter();

        assertThat(messages).containsExactly(QUEUE_FULL);
        verify(metadata.mock, timeout(WAIT_MILLIS).times(2)).write(anyString(), any());
        metadata.awaitStoredWrites(2, Duration.ofMillis(WAIT_MILLIS));
        assertThat(metadata.records.keySet()).containsExactly("task-t2", "task-t3");
    }

    @Test
    void enqueue_shouldQueueTheNewRecordAndTheWarningsOwnLogLine_withoutFailingTheCaller_whenTheQueueIsFull() throws InterruptedException {
        store = store(enabled(), 2);
        try (var logBuffer = new DashboardLogBuffer(store)) {
            store.enqueue(RecordKind.TASK, "t1", Map.of("taskId", "t1"));
            store.enqueue(RecordKind.TASK, "t2", Map.of("taskId", "t2"));
            logBuffer.start();

            assertThatCode(() -> store.enqueue(RecordKind.TASK, "t3", Map.of("taskId", "t3"))).doesNotThrowAnyException();
        }
        store.startWriter();

        verify(metadata.mock, timeout(WAIT_MILLIS).times(2)).write(anyString(), any());
        metadata.awaitStoredWrites(2, Duration.ofMillis(WAIT_MILLIS));
        assertThat(metadata.records).containsKey("task-t3");
        assertThat(metadata.records.values()).filteredOn(record -> record.path("kind").asText().equals("log"))
                .singleElement().satisfies(record -> assertThat(record.path("payload").path("message").asText()).isEqualTo(QUEUE_FULL));
    }

    @Test
    @Timeout(10)
    void writer_shouldLogAFailedWrite_andGoOnWithTheNextRecord() throws InterruptedException {
        doThrow(new IllegalStateException("Qdrant unreachable")).doAnswer(_ -> null).when(metadata.mock).write(eq("task-t1"), any());
        store.enqueue(RecordKind.TASK, "t1", Map.of("taskId", "t1"));
        store.enqueue(RecordKind.TASK, "t2", Map.of("taskId", "t2"));

        var messages = loggedMessagesOf(DashboardStateStore.class, () -> {
            store.startWriter();
            verify(metadata.mock, timeout(WAIT_MILLIS)).write(eq("task-t2"), any());
        });

        metadata.awaitStoredWrites(1, Duration.ofMillis(WAIT_MILLIS));
        assertThat(messages).containsExactly("Dashboard state write failed; continuing without persistence.");
        assertThat(metadata.records).containsOnlyKeys("task-t2");
    }

    @Test
    @Timeout(10)
    void close_shouldStopAWriteInFlight_withoutReportingAFailure() throws Exception {
        var isWriting = new CountDownLatch(1);
        doAnswer(_ -> {
            isWriting.countDown();
            try {
                Thread.sleep(Duration.ofSeconds(30));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The call to Qdrant was interrupted", e);
            }
            return null;
        }).when(metadata.mock).write(anyString(), any());
        store.enqueue(RecordKind.TASK, "t1", Map.of("taskId", "t1"));
        store.enqueue(RecordKind.TASK, "t2", Map.of("taskId", "t2"));
        store.startWriter();
        assertThat(isWriting.await(5, TimeUnit.SECONDS)).isTrue();

        var messages = loggedMessagesOf(DashboardStateStore.class, store::close);

        assertThat(messages).isEmpty();
        verify(metadata.mock, never()).write(eq("task-t2"), any());
    }

    @Test
    @Timeout(10)
    void writer_shouldStopWithItsFailure_whenAWriteThrowsAnError() {
        doThrow(new OutOfMemoryError("test heap exhausted")).when(metadata.mock).write(eq("task-t1"), any());
        store.enqueue(RecordKind.TASK, "t1", Map.of("taskId", "t1"));
        store.enqueue(RecordKind.TASK, "t2", Map.of("taskId", "t2"));

        var messages = loggedMessagesOf(DashboardStateStore.class, () -> {
            store.startWriter();
            verify(metadata.mock, after(300).never()).write(eq("task-t2"), any());
        });

        assertThat(messages).containsExactly("The dashboard state writer loop stopped; persistence is off until the next restart.");
    }

    @Test
    void prune_shouldDeleteTheRecordsOfEachKindStoredBeforeItsRetention_afterEnsuringTheCollection() {
        store.prune();

        var calls = inOrder(metadata.mock);
        calls.verify(metadata.mock).ensureCollection();
        calls.verify(metadata.mock).delete(olderThan("task", NOW.minus(Duration.ofDays(7))));
        calls.verify(metadata.mock).delete(olderThan("error", NOW.minus(Duration.ofDays(7))));
        calls.verify(metadata.mock).delete(olderThan("log", NOW.minus(Duration.ofDays(1))));
    }

    @Test
    void retentionCutoffs_shouldFollowTheConfiguredRetentions() {
        store = store(new OrchestratorConfig(environment(Map.of("DASHBOARD_PERSISTENCE_ENABLED", "true", "DASHBOARD_LOG_RETENTION_DAYS", "2",
                "DASHBOARD_HISTORY_RETENTION_DAYS", "10"))), DashboardStateStore.MAX_QUEUE_SIZE);

        assertThat(store.retentionCutoffs()).containsExactlyInAnyOrderEntriesOf(Map.of(RecordKind.LOG, NOW.minus(Duration.ofDays(2)),
                RecordKind.TASK, NOW.minus(Duration.ofDays(10)), RecordKind.ERROR, NOW.minus(Duration.ofDays(10))));
    }

    @Test
    void prune_shouldLogAFailure_withoutThrowingIt() {
        doThrow(new IllegalStateException("offline")).when(metadata.mock).ensureCollection();

        var messages = loggedMessagesOf(DashboardStateStore.class, () -> assertThatCode(store::prune).doesNotThrowAnyException());

        assertThat(messages).containsExactly("Dashboard-state maintenance could not reach Qdrant.");
    }

    @Test
    void prune_shouldEndInACancellation_withoutReportingIt_whenTheStoreIsStopping() {
        doThrow(new IllegalStateException("The call to Qdrant was interrupted")).when(metadata.mock).ensureCollection();
        Thread.currentThread().interrupt();
        try {
            var messages = loggedMessagesOf(DashboardStateStore.class,
                    () -> assertThatThrownBy(store::prune).isInstanceOf(CancellationException.class));

            assertThat(messages).isEmpty();
        } finally {
            Thread.interrupted();
        }
    }

    private DashboardStateStore store(OrchestratorConfig config, int capacity) {
        return new DashboardStateStore(config, metadata.mock, CLOCK, capacity);
    }

    private static OrchestratorConfig enabled() {
        return new OrchestratorConfig(environment(Map.of("DASHBOARD_PERSISTENCE_ENABLED", "true")));
    }

    private static VectorFilter olderThan(String kind, Instant cutoff) {
        return new VectorFilter(List.of(new FieldCondition("kind", new MatchValue(kind)), RangeCondition.before("storedAt", cutoff)),
                List.of());
    }

    private static List<String> fieldNamesOf(JsonNode record) {
        return record.propertyStream().map(Map.Entry::getKey).toList();
    }
}
