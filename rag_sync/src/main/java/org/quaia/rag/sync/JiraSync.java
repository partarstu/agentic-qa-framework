// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.JiraIssue;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncStateStore;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;

import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.utils.JsonMappers.toFields;

/**
 * Syncs the issues of one Jira project into the issues collection: issues gone from Jira are deleted, and the issues updated since the
 * project's cursor are indexed, whatever their status.
 */
@Singleton
public final class JiraSync implements SourceSync<JiraSyncRequest> {
    private static final Logger LOG = LoggerFactory.getLogger(JiraSync.class);
    static final Duration CURSOR_OVERLAP = Duration.ofSeconds(60);
    static final String DEFAULT_LAST_UPDATE = "1970-01-01T00:00:00Z";
    private static final DateTimeFormatter JQL_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm");
    private static final List<String> ID_FIELDS = List.of("id");
    private static final String PROJECT_KEY = "projectKey";

    private final RagSyncConfig config;
    private final JiraRestClient jira;
    private final Provider<VectorIndex> vectorIndex;
    private final Provider<MetadataRecords> metadataRecords;
    private final InstantSource clock;

    @Inject
    JiraSync(@NotNull RagSyncConfig config, @NotNull JiraRestClient jira, @NotNull Provider<VectorIndex> vectorIndex,
             @NotNull Provider<MetadataRecords> metadataRecords) {
        this(config, jira, vectorIndex, metadataRecords, InstantSource.system());
    }

    JiraSync(@NotNull RagSyncConfig config, @NotNull JiraRestClient jira, @NotNull Provider<VectorIndex> vectorIndex,
             @NotNull Provider<MetadataRecords> metadataRecords, @NotNull InstantSource clock) {
        this.config = config;
        this.jira = jira;
        this.vectorIndex = vectorIndex;
        this.metadataRecords = metadataRecords;
        this.clock = clock;
    }

    @Override
    public @NotNull SyncSource source() {
        return SyncSource.JIRA;
    }

    @Override
    public @NotNull SyncResult sync(@NotNull JiraSyncRequest request, @NotNull HeldLock lock) {
        return new Run(request.projectKey(), lock, vectorIndex.get(), new SyncStateStore(metadataRecords.get())).execute();
    }

    /** The stored time of a cursor written as JQL expects it, {@code yyyy-MM-dd HH:mm}, its zone left as it is. */
    static @NotNull String jqlTime(@NotNull String storedTime) {
        return LocalDateTime.parse(storedTime, SyncCursor.STORED_TIME).format(JQL_TIME);
    }

    /** The cursor time saved for a run that started at the given time: its start less the overlap, in UTC to the second. */
    static @NotNull String cursorTime(@NotNull Instant runStart) {
        return SyncCursor.storedTime(runStart.minus(CURSOR_OVERLAP));
    }

    private final class Run {
        private final String projectKey;
        private final HeldLock lock;
        private final VectorIndex index;
        private final SyncStateStore cursors;
        private final String collection = config.qdrant().ticketsCollectionName();

        private Run(String projectKey, HeldLock lock, VectorIndex index, SyncStateStore cursors) {
            this.projectKey = projectKey;
            this.lock = lock;
            this.index = index;
            this.cursors = cursors;
        }

        SyncResult execute() {
            LOG.info("Starting RAG sync for project {}.", projectKey);
            var runStart = clock.instant();
            lock.verifyHolder();
            if (!index.hasPoints(collection, projectFilter())) {
                resetSyncState();
            }
            deleteIssuesGoneFromJira();
            var lastUpdate = lastUpdate();
            var issues = issuesUpdatedSince(lastUpdate);
            LOG.info("Fetched {} issue(s) updated since {} for project {}.", issues.size(), lastUpdate, projectKey);
            lock.verifyHolder();
            int processedCount = index(issues);
            lock.verifyHolder();
            cursors.save(lock.scope(), new SyncCursor(cursorTime(runStart), processedCount));
            LOG.info("RAG sync for project {} completed; processed {} issue(s).", projectKey, processedCount);
            return new SyncResult(SyncStatus.COMPLETED, processedCount);
        }

        private VectorFilter projectFilter() {
            return new VectorFilter(List.of(new FieldCondition(PROJECT_KEY, new MatchValue(projectKey))), List.of());
        }

        private void resetSyncState() {
            LOG.info("No stored issues for {}; resetting its sync state for a full re-ingest.", lock.scope());
            cursors.reset(lock.scope());
        }

        private void deleteIssuesGoneFromJira() {
            var currentIds = new HashSet<PointId>();
            for (var issue : jira.searchIssues("project = \"%s\"".formatted(projectKey), ID_FIELDS)) {
                currentIds.add(PointId.of(Long.parseLong(issue.path("id").asText())));
            }
            var staleIds = index.scrollIdsByProject(collection, projectKey).stream()
                    .filter(id -> !currentIds.contains(id))
                    .distinct()
                    .toList();
            if (!staleIds.isEmpty()) {
                lock.verifyHolder();
                index.deleteByIds(collection, staleIds);
                LOG.info("Deleted {} stale issue(s) for project {}.", staleIds.size(), projectKey);
            }
        }

        private String lastUpdate() {
            return cursors.cursor(lock.scope(), SyncCursor.class)
                    .map(cursor -> requireNonNullElse(cursor.lastUpdate(), DEFAULT_LAST_UPDATE))
                    .orElse(DEFAULT_LAST_UPDATE);
        }

        private List<JiraIssue> issuesUpdatedSince(String lastUpdate) {
            var jql = "project = \"%s\" AND updated >= \"%s\"".formatted(projectKey, jqlTime(lastUpdate));
            return jira.searchIssues(jql, JiraIssue.REST_FIELDS).stream().map(issue -> JiraIssue.ofRestIssue(issue, projectKey)).toList();
        }

        private int index(List<JiraIssue> issues) {
            if (issues.isEmpty()) {
                return 0;
            }
            index.ensureCollection(collection);
            var records = issues.stream().map(JiraSync::indexedRecordOf).toList();
            index.upsert(collection, records, lock::verifyHolder);
            return issues.size();
        }
    }

    private static IndexedRecord indexedRecordOf(JiraIssue issue) {
        return new IndexedRecord(PointId.of(issue.id()), issue.embeddingText(), toFields(issue));
    }

    /**
     * The cursor of a scope: the time its last run without failures recorded, in UTC to the second, and how many items that run processed.
     *
     * @param lastUpdate the time as {@code yyyy-MM-ddTHH:mm:ssZ}
     */
    record SyncCursor(@Nullable String lastUpdate, int processedCount) {
        static final DateTimeFormatter STORED_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'Z'");

        static @NotNull SyncCursor at(@NotNull Instant time, int processedCount) {
            return new SyncCursor(storedTime(time), processedCount);
        }

        /** The time as a cursor stores it, {@code yyyy-MM-ddTHH:mm:ssZ} in UTC. */
        static @NotNull String storedTime(@NotNull Instant time) {
            return STORED_TIME.format(LocalDateTime.ofInstant(time, ZoneOffset.UTC));
        }
    }
}
