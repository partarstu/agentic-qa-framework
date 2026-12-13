// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.javalin.Javalin;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.clients.graph.GraphClient;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

@ExtendWith(MockitoExtension.class)
class RagSyncRoutesTest {
    private static final String KEY = "internal-key";

    @Mock
    private SyncRun syncRun;
    @Mock
    private JiraSync jiraSync;
    @Mock
    private TestCaseSync testCaseSync;
    @Mock
    private ConfluenceSync confluenceSync;
    @Captor
    private ArgumentCaptor<SourceSync<?>> sync;
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger routesLogger = (Logger) LoggerFactory.getLogger(RagSyncRoutes.class);
    private final Logger failureLogger = (Logger) LoggerFactory.getLogger(JavalinAppFactory.class);
    private Javalin server;

    @BeforeEach
    void captureLogs() {
        logged.start();
        routesLogger.addAppender(logged);
        failureLogger.addAppender(logged);
    }

    @AfterEach
    void stopServer() {
        routesLogger.detachAppender(logged);
        failureLogger.detachAppender(logged);
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void health_shouldAnswerOk_withoutAKey() throws Exception {
        var response = send("GET", "/health", null, null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"ok\"}");
    }

    @Test
    void health_shouldAnswerOk_evenWhenNoKeyIsConfigured() throws Exception {
        startWith(null);

        var response = request("GET", "/health", null, null);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void syncRoute_shouldAnswerServiceUnavailable_whenNoKeyIsConfigured() throws Exception {
        startWith(null);

        var response = request("POST", "/sync/jira", KEY, "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("{\"detail\":\"INTERNAL_SERVICE_API_KEY is not configured.\"}");
        verifyNoInteractions(syncRun);
    }

    @Test
    void syncRoute_shouldAnswerUnauthorized_beforeAnyWork_whenTheKeyIsWrong() throws Exception {
        var response = send("POST", "/sync/confluence", "wrong-key", "{\"spaceKey\": \"DEV\"}");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Unauthorized\"}");
        verifyNoInteractions(syncRun);
    }

    @Test
    void syncRoute_shouldAnswerUnauthorized_whenTheKeyIsMissing() throws Exception {
        var response = send("POST", "/sync/test_cases", null, "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(401);
        verifyNoInteractions(syncRun);
    }

    @Test
    void jiraRoute_shouldRunTheJiraSyncUnderTheOrchestratorsLockToken_andAnswerWithItsResult() throws Exception {
        when(syncRun.run(jiraSync, new JiraSyncRequest("PROJ"), "tok")).thenReturn(new SyncResult(SyncStatus.COMPLETED, 1));

        var response = send("POST", "/sync/jira", KEY, "{\"projectKey\": \"PROJ\", \"lockToken\": \"tok\"}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
        assertThat(response.body()).isEqualTo("""
                {"message":"Jira sync completed.","details":{"status":"completed","processedCount":1}}""");
    }

    @Test
    void testCasesRoute_shouldRunTheTestCaseSyncForTheProject_andAnswerWithItsResult() throws Exception {
        when(syncRun.run(testCaseSync, new JiraSyncRequest("PROJ"), null)).thenReturn(new SyncResult(SyncStatus.COMPLETED, 5));

        var response = send("POST", "/sync/test_cases", KEY, "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("""
                {"message":"Test-case sync completed.","details":{"status":"completed","processedCount":5}}""");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/sync/sharepoint | {\"driveId\": \"b!drive\", \"folderPath\": \"Specs\"} | sharepoint | SharePoint"})
    void syncRoute_shouldRunItsSourcesSync_andNameItAndTheStatusInTheMessage(String path, String body, String source, String label)
            throws Exception {
        when(syncRun.run(sync.capture(), any(), isNull())).thenReturn(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 2));

        var response = send("POST", path, KEY, body);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).startsWith("{\"message\":\"%s sync completed_with_errors.\",".formatted(label));
        assertThat(sync.getValue().source().value()).isEqualTo(source);
    }

    @Test
    void confluenceRoute_shouldRunTheConfluenceSync_andNameItAndTheStatusInTheMessage() throws Exception {
        when(syncRun.run(eq(confluenceSync), any(), isNull())).thenReturn(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 2));

        var response = send("POST", "/sync/confluence", KEY, "{\"spaceKey\": \"~DEV\", \"pageId\": 42}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).startsWith("{\"message\":\"Confluence sync completed_with_errors.\",");
    }

    @Test
    void confluenceRoute_shouldPassThePageIdAndTheFilters_andTheLockToken() throws Exception {
        var request = ArgumentCaptor.forClass(SyncRequest.class);
        when(syncRun.run(any(), request.capture(), eq("tok"))).thenReturn(new SyncResult(SyncStatus.COMPLETED, 1));

        send("POST", "/sync/confluence", KEY, """
                {"spaceKey": "DEV", "pageId": "123", "attachmentNamePattern": "^spec", "skipPageBody": true, "lockToken": "tok"}""");

        assertThat(request.getValue()).isEqualTo(new ConfluenceSyncRequest("DEV", 123L, "^spec", true));
    }

    @Test
    void sharePointRoute_shouldPassTheDriveFolderAndPattern_andRunWithoutAToken_whenNoneIsGiven() throws Exception {
        var request = ArgumentCaptor.forClass(SyncRequest.class);
        when(syncRun.run(any(), request.capture(), isNull())).thenReturn(new SyncResult(SyncStatus.COMPLETED, 1));

        send("POST", "/sync/sharepoint", KEY, "{\"driveId\": \"d-1\", \"folderPath\": \"Docs\", \"attachmentNamePattern\": \"^spec\"}");

        assertThat(request.getValue()).isEqualTo(new SharePointSyncRequest("d-1", "Docs", "^spec"));
    }

    @Test
    void syncRoute_shouldIgnoreUnknownFieldsOfTheBody() throws Exception {
        when(syncRun.run(jiraSync, new JiraSyncRequest("PROJ"), null)).thenReturn(new SyncResult(SyncStatus.COMPLETED, 0));

        var response = send("POST", "/sync/jira", KEY, "{\"projectKey\": \"PROJ\", \"source\": \"jira\"}");

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void syncRoute_shouldAnswerConflictWithTheReason_whenAnotherSyncHoldsTheLock() throws Exception {
        var lockHeld = TestLocks.lockHeld();
        when(syncRun.run(eq(jiraSync), any(), isNull())).thenThrow(lockHeld);

        var response = send("POST", "/sync/jira", KEY, "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Another sync already holds the lock for jira:PROJ.\"}");
    }

    @Test
    void syncRoute_shouldAnswerTheFailureWithItsClassAndMessage_whenTheRunFails() throws Exception {
        when(syncRun.run(eq(jiraSync), any(), isNull()))
                .thenThrow(new IllegalStateException("Jira configuration is missing (JIRA_URL, JIRA_USERNAME, or JIRA_API_TOKEN)."));

        var response = send("POST", "/sync/jira", KEY, "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo("""
                {"detail":"IllegalStateException: Jira configuration is missing (JIRA_URL, JIRA_USERNAME, or JIRA_API_TOKEN)."}""");
        assertThat(logged.list).filteredOn(event -> event.getLevel() == Level.ERROR).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("The request POST /sync/jira failed");
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
        });
    }

    @Test
    void syncRoute_shouldLogTheRefusalAtWarn_whenTheRequestIsInvalid() throws Exception {
        var response = send("POST", "/sync/jira", KEY, "{}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(logged.list).filteredOn(event -> event.getLevel() == Level.WARN).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("Refused a jira sync request: projectKey is required");
        });
    }

    @Test
    void syncRoute_shouldAnswerTheErrorWithItsClassAndMessage_whenTheRunEndsWithAnError() throws Exception {
        when(syncRun.run(eq(jiraSync), any(), isNull())).thenThrow(new StackOverflowError("deep"));

        var response = send("POST", "/sync/jira", KEY, "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo("{\"detail\":\"StackOverflowError: deep\"}");
    }

    @Test
    void syncRoute_shouldAnswerTheLostLockAsAFailure() throws Exception {
        var lockLost = TestLocks.lockLost();
        when(syncRun.run(eq(jiraSync), any(), eq("stale"))).thenThrow(lockLost);

        var response = send("POST", "/sync/jira", KEY, "{\"projectKey\": \"PROJ\", \"lockToken\": \"stale\"}");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo("""
                {"detail":"LockLostException: Lock for scope jira:PROJ was taken over before the run started."}""");
    }

    @Test
    void sharePointRoute_shouldRunTheSharePointSync() throws Exception {
        when(syncRun.run(sync.capture(), any(), isNull())).thenReturn(new SyncResult(SyncStatus.COMPLETED, 0));
        send("POST", "/sync/sharepoint", KEY, "{\"driveId\": \"b!drive\"}");

        assertThat(sync.getValue()).isInstanceOf(SharePointSync.class);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/sync/jira | {} | projectKey is required",
            "/sync/jira | {\"projectKey\": \"proj\"} | projectKey 'proj' does not match [A-Z][A-Z0-9_]*",
            "/sync/test_cases | {\"projectKey\": null} | projectKey is required",
            "/sync/confluence | {\"spaceKey\": \"DEV\", \"pageId\": 0} | pageId 0 is not a positive number",
            "/sync/sharepoint | {\"driveId\": \"a/b\"} | driveId 'a/b' does not match [A-Za-z0-9!._-]{1,200}"})
    void syncRoute_shouldAnswerUnprocessable_withTheReason_beforeAnyWork_whenTheRequestIsInvalid(String path, String body, String reason)
            throws Exception {
        var response = send("POST", path, KEY, body);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"%s\"}".formatted(reason));
        verifyNoInteractions(syncRun);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"spaceKey\": 123}", "{\"spaceKey\": true}", "{\"spaceKey\": \"DEV\", \"lockToken\": 7}", "not json", "",
            "null", "[]"})
    void syncRoute_shouldAnswerUnprocessable_beforeAnyWork_whenTheBodyIsNoValidRequest(String body) throws Exception {
        var response = send("POST", "/sync/confluence", KEY, body);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).startsWith("{\"detail\":\"");
        verifyNoInteractions(syncRun);
    }

    private void startWith(@Nullable String key) {
        var config = new RagSyncConfig(environment(Map.of("INTERNAL_SERVICE_API_KEY", key == null ? "" : key)));
        var sharePointSync = new SharePointSync(config, () -> mock(VectorIndex.class), () -> mock(MetadataRecords.class),
                mock(DocumentExtractor.class), () -> mock(GraphClient.class));
        server = new RagSyncRoutes(config, syncRun, jiraSync, testCaseSync, confluenceSync, sharePointSync).start("localhost", 0);
    }

    private HttpResponse<String> send(String method, String path, @Nullable String key, @Nullable String body) throws Exception {
        startWith(KEY);
        return request(method, path, key, body);
    }

    private HttpResponse<String> request(String method, String path, @Nullable String key, @Nullable String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(server.port(), path)))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("X-API-Key", key);
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
