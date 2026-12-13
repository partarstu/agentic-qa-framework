// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quaia.core.dto.JiraIssue;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.core.clients.vector.sync.SyncStateStore;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.JiraSync.SyncCursor;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.time.Instant;
import java.time.InstantSource;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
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
import static org.quaia.core.utils.JsonMappers.toFields;

class JiraSyncTest {
    private static final String COLLECTION = "jira_issues";
    private static final SyncScope SCOPE = new SyncScope("jira", "PROJ");
    private static final InstantSource CLOCK = InstantSource.fixed(Instant.parse("2026-11-16T08:00:30.750Z"));
    private static final String OTHER_RECORD_ID = "15957681701894266077";
    private static final String SEARCH = "/rest/api/2/search/jql";
    private static final String ALL_IDS_JQL = "project = \"PROJ\"";

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final VectorIndex index = mock(VectorIndex.class);
    private final SyncStateStore cursors = new SyncStateStore(metadata.mock);
    private final TestLocks locks = new TestLocks(metadata.mock, SCOPE);
    private final HeldLock lock = locks.lock();
    private final CheckedUpserts upserts = new CheckedUpserts(index);
    private WireMockServer jira;

    @BeforeEach
    void setUp() {
        jira = new WireMockServer(wireMockConfig().dynamicPort());
        jira.start();
        when(index.hasPoints(anyString(), any())).thenReturn(true);
        when(index.scrollIdsByProject(COLLECTION, "PROJ")).thenReturn(List.of());
        jiraFindsIds();
    }

    @AfterEach
    void stopJira() {
        jira.stop();
    }

    @Test
    void sync_shouldIndexEveryIssueUpdatedSinceTheCursor_whateverItsStatus_andSaveTheCursorAsTheRunStartLessAMinute() {
        cursors.save(SCOPE, new SyncCursor("2026-01-02T03:04:05Z", 9));
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"2026-01-02 03:04\"", """
                [{"id": "10001", "key": "PROJ-1", "fields": {"summary": "Login fails", "description": "Steps", "status": {"name": "Done"},
                  "issuetype": {"name": "Bug"}, "updated": "2026-11-15T10:00:00.000+0000"}},
                 {"id": "10002", "key": "PROJ-2", "fields": {"summary": null, "description": null, "status": {"name": "Closed"},
                  "issuetype": {"name": "Story"}, "updated": null}}]""");

        var result = sync(Map.of());

        assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 2));
        var expectedIssues = List.of(
                new JiraIssue(10001L, "PROJ-1", "Login fails", "Steps", "Bug", "Done", "PROJ", null, "2026-11-15T10:00:00.000+0000"),
                new JiraIssue(10002L, "PROJ-2", "", "", "Story", "Closed", "PROJ", null, null));
        assertThat(upsertedRecords()).containsExactly(
                new IndexedRecord(PointId.of(10001L), "Login fails\n\nSteps", toFields(expectedIssues.getFirst())),
                new IndexedRecord(PointId.of(10002L), "\n\n", toFields(expectedIssues.getLast())));
        assertThat(cursors.cursor(SCOPE, SyncCursor.class)).contains(new SyncCursor("2026-11-16T07:59:30Z", 2));
        verify(index).ensureCollection(COLLECTION);
    }

    @Test
    void sync_shouldStoreTheIssuesAndTheCursorUnderTheirCamelCaseNames() {
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", """
                [{"id": "10001", "key": "PROJ-1", "fields": {"summary": "Login fails", "description": "Steps", "status": {"name": "Done"},
                  "issuetype": {"name": "Bug"}, "updated": "2026-11-15T10:00:00.000+0000"}}]""");

        sync(Map.of());

        var issueFields = List.<Object>copyOf(((Map<?, ?>) upsertedRecords().getFirst().payload()).keySet());
        assertThat(issueFields).containsExactly("id", "key", "summary", "description", "issueType", "status", "projectKey", "source",
                "updatedAt");
        assertThat(metadata.records.get("sync-state-jira:PROJ").properties()).extracting(Map.Entry::getKey)
                .containsExactly("kind", "scope", "lastUpdate", "processedCount");
    }

    @Test
    void sync_shouldAskJiraForTheIdsAndTheIndexedFieldsOnly() {
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", "[]");

        sync(Map.of());

        jira.verify(getRequestedFor(urlPathEqualTo(SEARCH)).withQueryParam("jql", equalTo(ALL_IDS_JQL))
                .withQueryParam("fields", equalTo("id")));
        jira.verify(getRequestedFor(urlPathEqualTo(SEARCH)).withQueryParam("fields", equalTo("updated"))
                .withQueryParam("fields", equalTo("summary")).withQueryParam("fields", equalTo("description"))
                .withQueryParam("fields", equalTo("status")).withQueryParam("fields", equalTo("issuetype")));
    }

    @Test
    void sync_shouldDeleteTheStoredIssuesThatJiraNoLongerHas() {
        when(index.scrollIdsByProject(COLLECTION, "PROJ")).thenReturn(List.of(PointId.of(1L), PointId.of(2L), PointId.of(3L)));
        jiraFindsIds("1", "2");
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", "[]");

        sync(Map.of());

        verify(index).deleteByIds(COLLECTION, List.of(PointId.of(3L)));
    }

    @Test
    void sync_shouldDeleteNothing_whenEveryStoredIssueIsStillInJira() {
        when(index.scrollIdsByProject(COLLECTION, "PROJ")).thenReturn(List.of(PointId.of(1L)));
        jiraFindsIds("1", "2");
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", "[]");

        sync(Map.of());

        verify(index, never()).deleteByIds(anyString(), anyList());
    }

    @Test
    void sync_shouldResetTheCursor_andIndexFromTheStart_whenTheProjectHasNoStoredIssues() {
        cursors.save(SCOPE, new SyncCursor("2026-01-02T03:04:05Z", 9));
        when(index.hasPoints(eq(COLLECTION), any())).thenReturn(false);
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", "[]");

        sync(Map.of());

        var filter = ArgumentCaptor.forClass(VectorFilter.class);
        verify(index).hasPoints(eq(COLLECTION), filter.capture());
        var projectCondition = new FieldCondition("projectKey", new MatchValue("PROJ"));
        assertThat(filter.getValue()).isEqualTo(new VectorFilter(List.of(projectCondition), List.of()));
        assertThat(cursors.cursor(SCOPE, SyncCursor.class)).contains(new SyncCursor("2026-11-16T07:59:30Z", 0));
    }

    @Test
    void sync_shouldIndexFromTheStart_andLeaveOtherRecordsAlone_whenTheProjectHasNoCursorButStoredIssues() {
        metadata.store(OTHER_RECORD_ID, Map.of("projectKey", "PROJ", "lastUpdate", "2025-06-01T10:00:00Z"));
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", "[]");

        sync(Map.of());

        assertThat(metadata.records).containsKey(OTHER_RECORD_ID);
        jira.verify(getRequestedFor(urlPathEqualTo(SEARCH))
                .withQueryParam("jql", equalTo("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"")));
    }

    @Test
    void sync_shouldNeitherCreateTheCollectionNorWrite_whenNoIssueWasUpdated() {
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", "[]");

        assertThat(sync(Map.of())).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));

        verify(index, never()).ensureCollection(anyString());
        verify(index, never()).upsert(anyString(), anyList(), any());
    }

    @Test
    void sync_shouldEnsureTheCollection_thenUpsertEveryIssueInOneCheckedUpsert() {
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", issues(1, 2, 3));

        sync(Map.of());

        assertThat(upsertedRecords()).hasSize(3);
        var order = inOrder(index);
        order.verify(index).ensureCollection(COLLECTION);
        order.verify(index).upsert(eq(COLLECTION), anyList(), any());
    }

    @Test
    void sync_shouldWriteNothing_andSaveNoCursor_whenTheHolderCheckOfABatchFindsTheLockTakenOver() {
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", issues(1, 2, 3));
        doAnswer(call -> {
            locks.takeOver();
            return upserts.upsert(call);
        }).when(index).upsert(anyString(), anyList(), any());

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class)
                .hasMessage("Lock for scope jira:PROJ was taken over; this run stops without further writes.");

        assertThat(upserts.written()).isEmpty();
        assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
    }

    @Test
    void sync_shouldNeitherEnsureTheCollectionNorWrite_whenTheLockIsTakenOverWhileJiraIsSearched() {
        when(index.scrollIdsByProject(COLLECTION, "PROJ")).thenAnswer(call -> {
            locks.takeOver();
            return List.of();
        });
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", issues(1));

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        verify(index, never()).ensureCollection(anyString());
        assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
    }

    @Test
    void sync_shouldSaveNoCursor_whenTheLockIsTakenOverDuringTheLastBatch() {
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", issues(1));
        doAnswer(call -> {
            upserts.upsert(call);
            return locks.takeOver();
        }).when(index).upsert(anyString(), anyList(), any());

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        assertThat(upserts.written()).hasSize(1);
        assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
    }

    @Test
    void sync_shouldWriteNothing_whenTheLockIsTakenOverBeforeTheFirstBatch() {
        jiraFindsUpdatedIssues("project = \"PROJ\" AND updated >= \"1970-01-01 00:00\"", issues(1));
        doAnswer(call -> locks.takeOver()).when(index).ensureCollection(COLLECTION);

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        assertThat(upserts.written()).isEmpty();
    }

    @Test
    void sync_shouldStopBeforeAnyCallToJira_whenTheLockIsTakenOverBeforeTheRun() {
        locks.takeOver();

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        jira.verify(0, anyRequestedFor(anyUrl()));
        verify(index, never()).hasPoints(anyString(), any());
    }

    @Test
    void sync_shouldDeleteNothing_whenTheLockIsTakenOverBeforeTheStaleIssuesAreDeleted() {
        when(index.scrollIdsByProject(COLLECTION, "PROJ")).thenAnswer(call -> {
            locks.takeOver();
            return List.of(PointId.of(3L));
        });

        assertThatThrownBy(() -> sync(Map.of())).isInstanceOf(LockLostException.class);

        verify(index, never()).deleteByIds(anyString(), anyList());
    }

    @Test
    void sync_shouldFailNamingTheThreeSettings_whenTheJiraSettingsAreMissing() {
        var config = new RagSyncConfig(environment(Map.of("JIRA_URL", "")));

        assertThatThrownBy(() -> jiraSync(config).sync(new JiraSyncRequest("PROJ"), lock)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Jira configuration is missing (JIRA_URL, JIRA_USERNAME, or JIRA_API_TOKEN).");
    }

    @Test
    void jqlTime_shouldWriteTheStoredTimeToTheMinute_keepingItsClockTime() {
        assertThat(JiraSync.jqlTime("2026-01-02T03:04:05Z")).isEqualTo("2026-01-02 03:04");
    }

    @Test
    void jqlTime_shouldFail_whenTheStoredTimeHasAnotherForm() {
        assertThatThrownBy(() -> JiraSync.jqlTime("2026-01-02 03:04:05")).isInstanceOf(DateTimeParseException.class);
    }

    @Test
    void cursorTime_shouldBeTheRunStartLessSixtySeconds_inUtcToTheSecond() {
        assertThat(JiraSync.cursorTime(Instant.parse("2026-11-16T08:00:30.750Z"))).isEqualTo("2026-11-16T07:59:30Z");
        assertThat(JiraSync.CURSOR_OVERLAP).hasSeconds(60);
    }

    private SyncResult sync(Map<String, String> environment) {
        var settings = new HashMap<>(environment);
        settings.putIfAbsent("JIRA_URL", jira.baseUrl());
        settings.putIfAbsent("JIRA_USERNAME", "qa@example.com");
        settings.putIfAbsent("JIRA_API_TOKEN", "jira-token");
        return jiraSync(new RagSyncConfig(environment(settings))).sync(new JiraSyncRequest("PROJ"), lock);
    }

    private JiraSync jiraSync(RagSyncConfig config) {
        var jira = new JiraRestClient(config.jira(), new DocumentConversionClient(config));
        return new JiraSync(config, jira, () -> index, () -> metadata.mock, CLOCK);
    }

    private void jiraFindsIds(String... ids) {
        var issues = Arrays.stream(ids).map("{\"id\": \"%s\"}"::formatted).toList();
        jira.stubFor(get(urlPathEqualTo(SEARCH)).withQueryParam("jql", equalTo(ALL_IDS_JQL))
                .willReturn(okJson("{\"issues\": [%s]}".formatted(String.join(", ", issues)))));
    }

    private void jiraFindsUpdatedIssues(String jql, String issues) {
        jira.stubFor(get(urlPathEqualTo(SEARCH)).withQueryParam("jql", equalTo(jql))
                .willReturn(okJson("{\"issues\": %s}".formatted(issues))));
    }

    private static String issues(int... ids) {
        var issues = Arrays.stream(ids)
                .mapToObj("""
                        {"id": "%d", "key": "PROJ-%<d", "fields": {"summary": "s", "description": "d", "status": {"name": "To Do"},
                         "issuetype": {"name": "Story"}, "updated": null}}"""::formatted)
                .toList();
        return "[%s]".formatted(String.join(", ", issues));
    }

    private List<IndexedRecord> upsertedRecords() {
        return upserts.written();
    }

}
