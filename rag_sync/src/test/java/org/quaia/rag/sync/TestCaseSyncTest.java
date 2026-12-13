// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.dto.IndexedTestCase;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.clients.testmanagement.TestManagementClient.ListedTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.testmanagement.ZephyrClient;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

class TestCaseSyncTest {
    private static final String COLLECTION = "test_cases";
    private static final SyncScope SCOPE = new SyncScope("test_cases", "HARNESS");
    private static final Instant RUN_START = Instant.parse("2026-11-16T08:00:30.750Z");
    private static final String BEFORE_THE_RUN = "2026-01-01T00:00:00+00:00";
    private static final List<String> STORED_FIELDS = List.of("contentHash", "indexedAt");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final TestLocks locks = new TestLocks(metadata.mock, SCOPE);
    private final ZephyrClient testManagement = mock(ZephyrClient.class);
    private final VectorIndex index = mock(VectorIndex.class);
    private final VectorSearch search = mock(VectorSearch.class);
    private final HeldLock lock = locks.lock();
    private final CheckedUpserts upserts = new CheckedUpserts(index);

    @BeforeEach
    void setUp() {
        storedPoints(Map.of());
    }

    @Test
    void sync_shouldUpsertEveryListedTestCase_andReportItsCount_whenTheIndexIsEmpty() {
        listed(testCase("HARNESS-1", "Draft"), testCase("HARNESS-2", "Approved"));

        var result = sync(Map.of());

        assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 2));
        verify(index).ensureCollection(COLLECTION);
        assertThat(upsertedRecords()).containsExactly(indexed("HARNESS-1").toIndexedRecord(), indexed("HARNESS-2").toIndexedRecord());
        verify(index, never()).deleteByIds(anyString(), anyList());
    }

    @Test
    void sync_shouldEnsureTheCollection_beforeTheStoredPointsAreRead() {
        listed(testCase("HARNESS-1", "Draft"));

        sync(Map.of());

        var order = inOrder(index, search);
        order.verify(index).ensureCollection(COLLECTION);
        order.verify(search).scrollPayloadsById(COLLECTION, IndexedTestCase.projectFilter("HARNESS"), STORED_FIELDS);
    }

    @Test
    void sync_shouldUpsertAndDeleteNothing_whenTheStoredContentHashIsUnchanged() {
        listed(testCase("HARNESS-1", "Draft"));
        storedPoints(Map.of(pointId("HARNESS-1"), payload(indexed("HARNESS-1").contentHash(), BEFORE_THE_RUN)));

        var result = sync(Map.of());

        assertThat(result.processedCount()).isEqualTo(1);
        assertThat(upsertedRecords()).isEmpty();
        verify(index, never()).deleteByIds(anyString(), anyList());
    }

    @Test
    void sync_shouldUpsertAChangedTestCaseAgain() {
        listed(testCase("HARNESS-1", "Draft"), testCase("HARNESS-2", "Draft"));
        storedPoints(Map.of(pointId("HARNESS-1"), payload("different-hash", BEFORE_THE_RUN),
                pointId("HARNESS-2"), payload(indexed("HARNESS-2").contentHash(), BEFORE_THE_RUN)));

        sync(Map.of());

        assertThat(upsertedRecords()).containsExactly(indexed("HARNESS-1").toIndexedRecord());
    }

    @Test
    void sync_shouldUpsertAStoredPointAgain_whenItHasNoPayload() {
        listed(testCase("HARNESS-1", "Draft"));
        storedPoints(Map.of(pointId("HARNESS-1"), MissingNode.getInstance()));

        sync(Map.of());

        assertThat(upsertedRecords()).containsExactly(indexed("HARNESS-1").toIndexedRecord());
    }

    @Test
    void sync_shouldDeleteAStoredTestCase_thatTheListingNoLongerHas() {
        listed(testCase("HARNESS-1", "Draft"));
        storedPoints(Map.of(pointId("HARNESS-1"), payload("anything", BEFORE_THE_RUN),
                pointId("HARNESS-GONE"), payload("anything", BEFORE_THE_RUN)));

        sync(Map.of());

        verify(index).deleteByIds(COLLECTION, List.of(pointId("HARNESS-GONE")));
    }

    @Test
    void sync_shouldNeverDeleteAPoint_thatWasIndexedAfterTheRunStarted() {
        listed();
        storedPoints(Map.of(pointId("HARNESS-FRESH"), payload("h", "2026-11-16T08:05:30.750000+00:00")));

        sync(Map.of());

        verify(index, never()).deleteByIds(anyString(), anyList());
    }

    @Test
    void sync_shouldDeleteAnAbsentPoint_thatWasIndexedBeforeTheRunStarted() {
        listed();
        storedPoints(Map.of(pointId("HARNESS-OLD"), payload("h", BEFORE_THE_RUN)));

        var result = sync(Map.of());

        verify(index).deleteByIds(COLLECTION, List.of(pointId("HARNESS-OLD")));
        assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
    }

    @Test
    void sync_shouldWriteNothing_whenTheListingFails() {
        when(testManagement.listTestCases("HARNESS")).thenThrow(new IllegalStateException("TMS down"));
        storedPoints(Map.of(pointId("HARNESS-1"), payload("h", BEFORE_THE_RUN)));

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(IllegalStateException.class).hasMessage("TMS down");

        verify(index, never()).ensureCollection(anyString());
        assertThat(upsertedRecords()).isEmpty();
        verify(index, never()).deleteByIds(anyString(), anyList());
    }

    @Test
    void sync_shouldIndexEveryStatus_whenNoStatusFilterIsSet() {
        listed(testCase("HARNESS-1", "Draft"), testCase("HARNESS-2", ""));

        assertThat(sync(Map.of()).processedCount()).isEqualTo(2);
    }

    @Test
    void sync_shouldIndexOnlyTheTestCasesOfTheEligibleStatuses_andCountOnlyThem() {
        listed(testCase("HARNESS-1", "Draft"), testCase("HARNESS-2", "Approved"), testCase("HARNESS-3", "Deprecated"));

        var result = sync(Map.of("TEST_CASE_INDEX_STATUSES", "Approved,Deprecated"));

        assertThat(result.processedCount()).isEqualTo(2);
        assertThat(upsertedRecords()).extracting(IndexedRecord::id).containsExactly(pointId("HARNESS-2"), pointId("HARNESS-3"));
    }

    @Test
    void sync_shouldDeleteAStoredTestCaseOfAStatusThatIsNoLongerEligible() {
        listed(testCase("HARNESS-1", "Draft"));
        storedPoints(Map.of(pointId("HARNESS-1"), payload("h", BEFORE_THE_RUN)));

        sync(Map.of("TEST_CASE_INDEX_STATUSES", "Approved"));

        verify(index).deleteByIds(COLLECTION, List.of(pointId("HARNESS-1")));
    }

    @Test
    void sync_shouldUpsertEveryChangedTestCaseInOneCheckedUpsert_afterEnsuringTheCollection() {
        listed(testCase("HARNESS-1", "Draft"), testCase("HARNESS-2", "Draft"), testCase("HARNESS-3", "Draft"));

        sync(Map.of());

        assertThat(upsertedRecords()).hasSize(3);
        var order = inOrder(index);
        order.verify(index).ensureCollection(COLLECTION);
        order.verify(index).upsert(eq(COLLECTION), anyList(), any());
    }

    @Test
    void sync_shouldNeitherEnsureTheCollectionNorWrite_whenTheLockIsTakenOverWhileTheProjectIsListed() {
        when(testManagement.listTestCases("HARNESS")).thenAnswer(_ -> {
            locks.takeOver();
            return List.of(testCase("HARNESS-1", "Draft"));
        });

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        verify(index, never()).ensureCollection(anyString());
        assertThat(upsertedRecords()).isEmpty();
    }

    @Test
    void sync_shouldWriteNothing_whenTheLockIsTakenOverBeforeTheFirstBatch() {
        listed(testCase("HARNESS-1", "Draft"));
        doAnswer(_ -> locks.takeOver()).when(index).ensureCollection(COLLECTION);

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        assertThat(upsertedRecords()).isEmpty();
    }

    @Test
    void sync_shouldWriteNothing_whenTheHolderCheckOfABatchFindsTheLockTakenOver() {
        listed(testCase("HARNESS-1", "Draft"), testCase("HARNESS-2", "Draft"));
        doAnswer(call -> {
            locks.takeOver();
            return upserts.upsert(call);
        }).when(index).upsert(anyString(), anyList(), any());

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        assertThat(upsertedRecords()).isEmpty();
    }

    @Test
    void sync_shouldDeleteNothing_whenTheLockIsTakenOverBeforeTheStaleTestCasesAreDeleted() {
        listed();
        when(search.scrollPayloadsById(COLLECTION, IndexedTestCase.projectFilter("HARNESS"), STORED_FIELDS)).thenAnswer(_ -> {
            locks.takeOver();
            return new LinkedHashMap<>(Map.of(pointId("HARNESS-OLD"), payload("h", BEFORE_THE_RUN)));
        });

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        verify(index, never()).deleteByIds(anyString(), anyList());
    }

    @Test
    void source_shouldBeTheTestCaseScopeOfTheLocksAndOutcomes() {
        var sync = new TestCaseSync(new RagSyncConfig(environment(Map.of())), () -> testManagement, () -> index, () -> search);

        assertThat(sync.source()).isEqualTo(SyncSource.TEST_CASES);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"indexedAt\": null}", "{\"indexedAt\": \"\"}", "{\"indexedAt\": \"garbage\"}",
            "{\"indexedAt\": \"2026-12-01T00:00:00\"}", "{\"indexedAt\": 5}", "{\"indexedAt\": \"2026-01-01T00:00:00+00:00\"}",
            "{\"indexedAt\": \"2026-11-16T08:00:30.749999+00:00\"}", "{\"indexedAt\": \"2026-11-16T10:00:30+02:00\"}"})
    void isIndexedBefore_shouldBeTrue_forATimeBeforeTheRunStart_andForAMissingBlankUnparsableOrOffsetlessOne(String payload)
            throws Exception {
        assertThat(TestCaseSync.isIndexedBefore(JSON.readTree(payload), RUN_START)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-16T08:00:30.750+00:00", "2026-11-16T08:00:31Z", "2026-11-16T09:00:30.750000+01:00"})
    void isIndexedBefore_shouldBeFalse_forTheRunStartOrALaterTime_inAnyOffset(String indexedAt) {
        assertThat(TestCaseSync.isIndexedBefore(payload("h", indexedAt), RUN_START)).isFalse();
    }

    private SyncResult sync(Map<String, String> environment) {
        var sync = new TestCaseSync(new RagSyncConfig(environment(environment)), () -> testManagement, () -> index, () -> search,
                InstantSource.fixed(RUN_START));
        return sync.sync(new JiraSyncRequest("HARNESS"), lock);
    }

    private void listed(ListedTestCase... testCases) {
        when(testManagement.listTestCases("HARNESS")).thenReturn(Arrays.asList(testCases));
    }

    private void storedPoints(Map<PointId, JsonNode> points) {
        SequencedMap<PointId, JsonNode> stored = new LinkedHashMap<>(points);
        when(search.scrollPayloadsById(COLLECTION, IndexedTestCase.projectFilter("HARNESS"), STORED_FIELDS)).thenReturn(stored);
    }

    private static ListedTestCase testCase(String key, String status) {
        return new ListedTestCase(storedTestCase(key), status);
    }

    private static StoredTestCase storedTestCase(String key) {
        return new StoredTestCase(key, List.of("automated"), "Test case %s".formatted(key), "Verify %s".formatted(key), "", null,
                List.of(new TestStep("Do it", List.of("input"), "It worked")), null, List.of());
    }

    private static IndexedTestCase indexed(String key) {
        return IndexedTestCase.of("HARNESS", storedTestCase(key), RUN_START);
    }

    private static PointId pointId(String key) {
        return PointId.nameBased("quaia:test-case:%s".formatted(key));
    }

    private static JsonNode payload(String contentHash, String indexedAt) {
        return JSON.createObjectNode().put("contentHash", contentHash).put("indexedAt", indexedAt);
    }

    private List<IndexedRecord> upsertedRecords() {
        return upserts.written();
    }
}
