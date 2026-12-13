// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import io.avaje.inject.BeanScope;
import io.javalin.http.HttpStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.workflows.RagSyncTrigger.JobStarted;
import org.quaia.orchestrator.workflows.RagSyncTrigger.ServiceAnswered;
import org.quaia.orchestrator.workflows.RagSyncTrigger.SyncStart;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.stream.Stream;

import static io.javalin.http.HttpStatus.BAD_GATEWAY;
import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;

class SyncRoutesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API_KEY = "workflow-key";
    private static final RagSyncTrigger TRIGGER = mock(RagSyncTrigger.class);

    private static BeanScope scope;
    private static int port;

    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger routesLogger = (Logger) LoggerFactory.getLogger(SyncRoutes.class);

    @BeforeAll
    static void startServer() {
        port = freePort();
        var config = startableWith(Map.of("PORT", String.valueOf(port), "ORCHESTRATOR_API_KEY", API_KEY));
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), any(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                .bean(ModelFactory.class, modelFactory).bean(RagSyncTrigger.class, TRIGGER).build();
        scope.get(OrchestratorServer.class).start();
    }

    @AfterAll
    static void stopServer() {
        scope.close();
    }

    @BeforeEach
    void setUp() {
        reset(TRIGGER);
        logged.start();
        routesLogger.addAppender(logged);
    }

    @AfterEach
    void detachLog() {
        routesLogger.detachAppender(logged);
    }

    static Stream<Arguments> syncRoutes() {
        return Stream.of(
                arguments("/update-test-case-db", "{\"projectKey\": \"PROJ\"}", SyncSource.TEST_CASES, new JiraSyncRequest("PROJ")),
                arguments("/update-jira-db", "{\"projectKey\": \"PROJ\"}", SyncSource.JIRA, new JiraSyncRequest("PROJ")),
                arguments("/update-sharepoint-db", """
                        {"driveId": "b!abc-1", "folderPath": "Shared/Specs", "attachmentNamePattern": "^.*\\\\.pdf$"}""",
                        SyncSource.SHAREPOINT, new SharePointSyncRequest("b!abc-1", "Shared/Specs", "^.*\\.pdf$")),
                arguments("/update-confluence-db", """
                        {"spaceKey": "~dev", "pageId": 12345, "attachmentNamePattern": "^report.*\\\\.pdf$", "skipPageBody": true}""",
                        SyncSource.CONFLUENCE, new ConfluenceSyncRequest("~dev", 12345L, "^report.*\\.pdf$", true)),
                arguments("/update-confluence-db", "{\"spaceKey\": \"~john.doe\"}", SyncSource.CONFLUENCE,
                        new ConfluenceSyncRequest("~john.doe", null, null, false)));
    }

    @ParameterizedTest
    @MethodSource("syncRoutes")
    void syncRoute_shouldTriggerTheSyncOfItsSourceWithTheValidatedRequest(String path, String body, SyncSource source, SyncRequest request)
            throws Exception {
        when(TRIGGER.trigger(any(), any())).thenReturn(new JobStarted("exec-1"));

        var response = post(path, body);

        assertThat(response.statusCode()).isEqualTo(202);
        verify(TRIGGER).trigger(source, request);
    }

    @Test
    void jiraRoutes_shouldLogTheProjectTheyTrigger() throws Exception {
        when(TRIGGER.trigger(any(), any())).thenReturn(new JobStarted("exec-1"));

        post("/update-test-case-db", "{\"projectKey\": \"PROJ\"}");
        post("/update-jira-db", "{\"projectKey\": \"PROJ\"}");
        post("/update-confluence-db", "{\"spaceKey\": \"DEV\"}");

        assertThat(logged.list).extracting(ILoggingEvent::getLevel, ILoggingEvent::getFormattedMessage).containsExactly(
                tuple(Level.INFO, "Triggering test-case RAG sync for project PROJ"),
                tuple(Level.INFO, "Triggering RAG sync for Jira project PROJ"));
    }

    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                arguments("/update-jira-db", "{\"projectKey\": \"invalid key!\"}", "projectKey"),
                arguments("/update-test-case-db", "{\"projectKey\": \"proj\"}", "projectKey"),
                arguments("/update-jira-db", "{}", "projectKey"),
                arguments("/update-confluence-db", "{\"spaceKey\": \"DEV\", \"attachmentNamePattern\": \"([unclosed\"}",
                        "Invalid name pattern"),
                arguments("/update-confluence-db", "{\"spaceKey\": \"DEV\", \"attachmentNamePattern\": \"(a+)+b\"}",
                        "nested repetition"),
                arguments("/update-confluence-db", "{\"spaceKey\": \"DEV\", \"pageId\": -5}", "pageId -5 is not a positive number"),
                arguments("/update-confluence-db", "{\"spaceKey\": \"space key\"}", "spaceKey"),
                arguments("/update-sharepoint-db", "{\"driveId\": \"../sites/root/drive\"}", "driveId"),
                arguments("/update-sharepoint-db", "{\"driveId\": \"b!abc/items\"}", "driveId"),
                arguments("/update-sharepoint-db", "{\"driveId\": \"b!abc?select=id\"}", "driveId"));
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void syncRoute_shouldRefuseAnInvalidRequestWith422_beforeTakingAnyLock(String path, String body, String reason) throws Exception {
        var response = post(path, body);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(json(response.body()).path("detail").asText()).contains(reason);
        verifyNoInteractions(TRIGGER);
    }

    static Stream<Arguments> starts() {
        var serviceAnswer = "{\"message\": \"Jira sync completed.\", \"details\": {\"status\": \"completed\", \"processedCount\": 2}}";
        return Stream.of(
                arguments(new JobStarted("projects/p/locations/us-central1/operations/abc123"), 202,
                        "{\"message\": \"RAG sync started.\", \"execution\": \"projects/p/locations/us-central1/operations/abc123\"}"),
                arguments(new JobStarted(null), 202, "{\"message\": \"RAG sync started.\", \"execution\": null}"),
                arguments(new ServiceAnswered(200, json(serviceAnswer)), 200, serviceAnswer),
                arguments(new ServiceAnswered(401, json("{\"detail\": \"Unauthorized\"}")), 401,
                        "{\"detail\": {\"detail\": \"Unauthorized\"}}"),
                arguments(new ServiceAnswered(409, json("{\"detail\": \"locked\"}")), 409, "{\"detail\": {\"detail\": \"locked\"}}"),
                arguments(new ServiceAnswered(202, json("{\"accepted\": true}")), 202,
                        "{\"message\": \"RAG sync started.\", \"execution\": null}"));
    }

    @ParameterizedTest
    @MethodSource("starts")
    void syncRoute_shouldAnswerWithTheStart_andARefusalOfTheServiceWithItsStatus(SyncStart start, int status, String body)
            throws Exception {
        when(TRIGGER.trigger(any(), any())).thenReturn(start);

        var response = post("/update-jira-db", "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(json(response.body())).isEqualTo(json(body));
    }

    static Stream<HttpStatus> failureStatuses() {
        return Stream.of(SERVICE_UNAVAILABLE, CONFLICT, BAD_GATEWAY);
    }

    @ParameterizedTest
    @MethodSource("failureStatuses")
    void syncRoute_shouldAnswerAFailedStartWithItsStatusAndDetail(HttpStatus status) throws Exception {
        when(TRIGGER.trigger(any(), any())).thenThrow(new HttpFailure(status, "The start failed."));

        var response = post("/update-jira-db", "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(status.getCode());
        assertThat(response.body()).isEqualTo("{\"detail\":\"The start failed.\"}");
    }

    @Test
    void beanScope_shouldServeTheSyncRoutesWithTheProcessWideTrigger() {
        var config = startableWith(Map.of());
        try (var moduleScope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config).build()) {
            assertThat(moduleScope.list(RouteGroup.class)).hasAtLeastOneElementOfType(SyncRoutes.class);
            assertThat(moduleScope.get(RagSyncTrigger.class)).isSameAs(moduleScope.get(RagSyncTrigger.class));
        }
    }

    private static HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path)))
                .header("X-API-Key", API_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
