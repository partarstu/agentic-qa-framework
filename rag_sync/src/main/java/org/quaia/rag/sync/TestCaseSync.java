// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.IndexedTestCase;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.testmanagement.TestManagementClient.ListedTestCase;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.time.Instant;
import java.time.InstantSource;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

import static java.util.stream.Collectors.toSet;
import static org.quaia.core.dto.IndexedTestCase.CONTENT_HASH_FIELD;
import static org.quaia.core.dto.IndexedTestCase.INDEXED_AT_FIELD;

/**
 * Resyncs every test case of one project into the test case collection: new and changed test cases are indexed, and stored ones that the
 * test management system no longer lists are deleted unless they were indexed after the run started.
 */
@Singleton
public final class TestCaseSync implements SourceSync<JiraSyncRequest> {
    private static final Logger LOG = LoggerFactory.getLogger(TestCaseSync.class);
    private static final List<String> STORED_FIELDS = List.of(CONTENT_HASH_FIELD, INDEXED_AT_FIELD);
    private static final String ALL_STATUSES = "all";

    private final RagSyncConfig config;
    private final Provider<TestManagementClient> testManagement;
    private final Provider<VectorIndex> vectorIndex;
    private final Provider<VectorSearch> vectorSearch;
    private final InstantSource clock;

    @Inject
    TestCaseSync(@NotNull RagSyncConfig config, @NotNull Provider<TestManagementClient> testManagement,
                 @NotNull Provider<VectorIndex> vectorIndex, @NotNull Provider<VectorSearch> vectorSearch) {
        this(config, testManagement, vectorIndex, vectorSearch, InstantSource.system());
    }

    TestCaseSync(@NotNull RagSyncConfig config, @NotNull Provider<TestManagementClient> testManagement,
                 @NotNull Provider<VectorIndex> vectorIndex, @NotNull Provider<VectorSearch> vectorSearch, @NotNull InstantSource clock) {
        this.config = config;
        this.testManagement = testManagement;
        this.vectorIndex = vectorIndex;
        this.vectorSearch = vectorSearch;
        this.clock = clock;
    }

    @Override
    public @NotNull SyncSource source() {
        return SyncSource.TEST_CASES;
    }

    /** Lists the whole project before anything is written, so that a failed listing leaves the stored test cases as they are. */
    @Override
    public @NotNull SyncResult sync(@NotNull JiraSyncRequest request, @NotNull HeldLock lock) {
        return new Run(request.projectKey(), lock, vectorIndex.get()).execute();
    }

    /** Whether the stored point was indexed before the run started; a point without a readable time and offset counts as stale. */
    static boolean isIndexedBefore(@NotNull JsonNode payload, @NotNull Instant runStart) {
        var indexedAt = payload.path(INDEXED_AT_FIELD);
        if (indexedAt.isMissingNode() || indexedAt.isNull() || indexedAt.asText().isEmpty()) {
            return true;
        }
        try {
            return OffsetDateTime.parse(indexedAt.asText()).toInstant().isBefore(runStart);
        } catch (DateTimeParseException e) {
            LOG.warn("Stored test-case point has an unparsable indexedAt ({}); treating as stale.", indexedAt);
            return true;
        }
    }

    private final class Run {
        private final String projectKey;
        private final HeldLock lock;
        private final VectorIndex index;
        private final String collection = config.qdrant().testCasesCollectionName();

        private Run(String projectKey, HeldLock lock, VectorIndex index) {
            this.projectKey = projectKey;
            this.lock = lock;
            this.index = index;
        }

        SyncResult execute() {
            LOG.info("Starting test-case RAG sync for project {}.", projectKey);
            var runStart = clock.instant();
            var listed = testManagement.get().listTestCases(projectKey);
            var eligible = eligibleForIndexing(listed);
            var statusFilter = config.getTestCaseIndexStatuses();
            LOG.info("Listed {} test case(s), {} eligible for indexing (status filter: {}).", listed.size(), eligible.size(),
                    statusFilter.isEmpty() ? ALL_STATUSES : statusFilter);
            var indexedAt = clock.instant();
            var records = eligible.stream().map(item -> IndexedTestCase.of(projectKey, item.testCase(), indexedAt)).toList();

            lock.verifyHolder();
            index.ensureCollection(collection);
            var stored = vectorSearch.get().scrollPayloadsById(collection, IndexedTestCase.projectFilter(projectKey), STORED_FIELDS);
            upsertNewAndChanged(records, stored);
            deleteStale(records, stored, runStart);
            LOG.info("Test-case RAG sync for project {} completed; indexed {}.", projectKey, records.size());
            return new SyncResult(SyncStatus.COMPLETED, records.size());
        }

        private List<ListedTestCase> eligibleForIndexing(List<ListedTestCase> listed) {
            var allowedStatuses = config.getTestCaseIndexStatuses();
            if (allowedStatuses.isEmpty()) {
                return listed;
            }
            return listed.stream().filter(item -> allowedStatuses.contains(item.status())).toList();
        }

        private void upsertNewAndChanged(List<IndexedTestCase> records, Map<PointId, JsonNode> stored) {
            var changed = records.stream()
                    .filter(record -> !isStoredUnchanged(record, stored))
                    .map(IndexedTestCase::toIndexedRecord)
                    .toList();
            index.upsert(collection, changed, lock::verifyHolder);
            LOG.info("Upserted {} new or changed test case(s) for project {}.", changed.size(), projectKey);
        }

        private void deleteStale(List<IndexedTestCase> records, Map<PointId, JsonNode> stored, Instant runStart) {
            var currentIds = records.stream().map(IndexedTestCase::pointId).collect(toSet());
            var staleIds = stored.entrySet().stream()
                    .filter(point -> !currentIds.contains(point.getKey()) && isIndexedBefore(point.getValue(), runStart))
                    .map(Map.Entry::getKey)
                    .toList();
            if (!staleIds.isEmpty()) {
                lock.verifyHolder();
                index.deleteByIds(collection, staleIds);
                LOG.info("Deleted {} stale test case(s) for project {}.", staleIds.size(), projectKey);
            }
        }
    }

    private static boolean isStoredUnchanged(IndexedTestCase record, Map<PointId, JsonNode> stored) {
        var payload = stored.get(record.pointId());
        return payload != null && record.contentHash().equals(payload.path(CONTENT_HASH_FIELD).textValue());
    }
}
