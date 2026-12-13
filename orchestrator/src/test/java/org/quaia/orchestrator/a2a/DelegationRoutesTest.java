// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import io.avaje.inject.BeanScope;
import io.javalin.http.Context;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.AgentExecutionResource;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.DashboardAuth;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;

import static java.util.UUID.randomUUID;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_AGENT;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;
import static org.quaia.orchestrator.TestOrchestratorServers.serving;

class DelegationRoutesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "internal-key";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class KeyCheck {
        private final AgentExecutionResource agentExecution = mock(AgentExecutionResource.class);
        private OrchestratorServer server;
        private int port;

        @BeforeAll
        void startServer() {
            doAnswer(invocation -> invocation.<Context>getArgument(0).result("{\"jsonrpc\": \"2.0\"}"))
                    .when(agentExecution).handle(any());
            doAnswer(invocation -> invocation.<Context>getArgument(0).result("{\"name\": \"card\"}"))
                    .when(agentExecution).getAgentCard(any());
            port = freePort();
            server = routesServer(port, Map.of("INTERNAL_SERVICE_API_KEY", KEY), agentExecution);
            server.start();
        }

        @AfterAll
        void stopServer() {
            server.close();
        }

        @AfterEach
        void forgetCalls() {
            clearInvocations(agentExecution);
        }

        @Test
        void card_shouldBeServed_withTheKey() throws Exception {
            var response = send(port, "GET", "/a2a/.well-known/agent-card.json", KEY);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("{\"name\": \"card\"}");
        }

        @ParameterizedTest
        @CsvSource({"POST, /a2a", "POST, /a2a/"})
        void endpoint_shouldRunTheRequest_withTheKey(String method, String path) throws Exception {
            var response = send(port, method, path, KEY);

            assertThat(response.statusCode()).isEqualTo(200);
            verify(agentExecution).handle(any());
        }

        @ParameterizedTest
        @CsvSource(nullValues = "NONE", value = {"GET, /a2a/.well-known/agent-card.json, NONE",
                "GET, /a2a/.well-known/agent-card.json, wrong", "POST, /a2a/, NONE", "POST, /a2a, wrong", "POST, /a2a/, ''",
                "GET, /a2a/unknown, wrong"})
        void everyRequest_shouldBeRefusedWith401_withoutTheRightKey(String method, String path, @Nullable String key) throws Exception {
            var response = send(port, method, path, key);

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("{\"detail\": \"Unauthorized\"}"));
            verify(agentExecution, never()).handle(any());
            verify(agentExecution, never()).getAgentCard(any());
        }
    }

    @Test
    void everyRequest_shouldBeRefusedWith503AndLogged_whileNoKeyIsConfigured() throws Exception {
        var port = freePort();
        var agentExecution = mock(AgentExecutionResource.class);
        var server = routesServer(port, Map.of("INTERNAL_SERVICE_API_KEY", ""), agentExecution);
        server.start();
        try {
            for (var request : List.of(List.of("POST", "/a2a/"), List.of("GET", "/a2a/.well-known/agent-card.json"))) {
                var responses = new ArrayList<HttpResponse<String>>();
                var logged = loggedMessagesOf("org.quaia.core.InboundCredentialCheck",
                        () -> responses.add(sendUnchecked(port, request.getFirst(), request.getLast(), "any-key")));

                assertThat(responses.getFirst().statusCode()).as(request.toString()).isEqualTo(503);
                assertThat(JSON.readTree(responses.getFirst().body()))
                        .isEqualTo(JSON.readTree("{\"detail\": \"Server authentication is not configured.\"}"));
                assertThat(logged).contains("INTERNAL_SERVICE_API_KEY is not configured; rejecting a request to the delegation endpoint.");
            }
            verify(agentExecution, never()).handle(any());
        } finally {
            server.close();
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class ThroughTheA2aClient {
        private final TaskDispatcher dispatcher = mock(TaskDispatcher.class);
        private final A2aAgentClient client = new A2aAgentClient();
        private BeanScope scope;
        private String baseUrl;
        private Map<String, String> headers;

        @BeforeAll
        void startServer() {
            var port = freePort();
            var config = startableWith(Map.of("PORT", String.valueOf(port), "INTERNAL_SERVICE_API_KEY", KEY,
                    "ORCHESTRATOR_URL", "http://localhost:%d".formatted(port), "AGENT_DISCOVERY_PORTS", ""));
            var modelFactory = mock(ModelFactory.class);
            when(modelFactory.getModel(anyString(), any(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
            when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
            scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                    .bean(ModelFactory.class, modelFactory).bean(TaskDispatcher.class, dispatcher).build();
            scope.get(OrchestratorServer.class).start();
            baseUrl = "http://localhost:%d/a2a".formatted(port);
            headers = Map.of("X-API-Key", KEY);
        }

        @AfterAll
        void stopServer() {
            scope.close();
        }

        @AfterEach
        void forgetStubs() {
            reset(dispatcher);
        }

        @Test
        void delegation_shouldReturnTheArtifactsOfTheSelectedAgent() throws Exception {
            var selection = new Artifact("a1", "agentExecutionResult", null, List.of(new DataPart(Map.of("items", List.of()))), null, null);
            var capability = "Summarize the release notes";
            when(dispatcher.delegate(any(), eq(capability), eq(capability), eq(Duration.ofSeconds(900))))
                    .thenReturn(dispatched(new TaskStatus(TASK_STATE_COMPLETED), List.of(selection)));
            var card = client.fetchCard(baseUrl, headers, Duration.ofSeconds(10));

            var events = runToTheEnd(card);

            assertThat(card.name()).isEqualTo("QuAIA Orchestrator");
            assertThat(lastState(events)).isEqualTo(TASK_STATE_COMPLETED);
            assertThat(artifactsOf(events)).singleElement().satisfies(artifact -> {
                assertThat(artifact.name()).isEqualTo("agentExecutionResult");
                assertThat(artifact.parts()).singleElement().isInstanceOfSatisfying(DataPart.class,
                        part -> assertThat(part.data()).isEqualTo(Map.of("items", List.of())));
            });
        }

        @Test
        void delegation_shouldFailTheTaskAndRecordTheError_whenTheAgentFailsIt() throws Exception {
            var reason = new Message(ROLE_AGENT, List.of(new TextPart("Invalid request: The test case name is blank")), "m-1", null, null,
                    null, null, null);
            when(dispatcher.delegate(any(), anyString(), anyString(), any()))
                    .thenReturn(dispatched(new TaskStatus(TASK_STATE_FAILED, reason, null), List.of()));
            var card = client.fetchCard(baseUrl, headers, Duration.ofSeconds(10));

            var events = runToTheEnd(card);

            assertThat(lastState(events)).isEqualTo(TASK_STATE_FAILED);
            assertThat(lastStatusText(events)).isEqualTo("""
                    Task for Summarize the release notes has an unexpected status 'TASK_STATE_FAILED'. \
                    Root cause: Invalid request: The test case name is blank""");
            assertThat(scope.get(ErrorHistory.class).all()).extracting(ErrorRecord::message).contains(lastStatusText(events));
        }

        @Test
        void delegation_shouldFailTheTaskAndRecordTheErrorOnce_whenTheAgentCompletesWithoutArtifacts() throws Exception {
            when(dispatcher.delegate(any(), anyString(), anyString(), any()))
                    .thenReturn(dispatched(new TaskStatus(TASK_STATE_COMPLETED), List.of()));
            var card = client.fetchCard(baseUrl, headers, Duration.ofSeconds(10));

            var events = runToTheEnd(card);

            var reason = "Received no execution results from the agent after it executed Summarize the release notes.";
            assertThat(lastState(events)).isEqualTo(TASK_STATE_FAILED);
            assertThat(lastStatusText(events)).isEqualTo(reason);
            assertThat(scope.get(ErrorHistory.class).all()).extracting(ErrorRecord::message).containsOnlyOnce(reason);
        }

        @Test
        void cancel_shouldStopTheDelegation_andEndTheTaskAsCanceled() throws Exception {
            var sending = new CountDownLatch(1);
            when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenAnswer(_ -> {
                sending.countDown();
                try {
                    new CountDownLatch(1).await(20, SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("Task 'Summarize the release notes' was cancelled.");
                }
                return dispatched(new TaskStatus(TASK_STATE_COMPLETED), List.of());
            });
            var card = client.fetchCard(baseUrl, headers, Duration.ofSeconds(10));

            try (var stream = client.send(card, delegationMessage(), headers)) {
                var taskId = awaitWorking(stream);
                assertThat(sending.await(10, SECONDS)).isTrue();

                assertThat(client.cancel(card, taskId, headers, Duration.ofSeconds(10))).isTrue();

                assertThat(lastState(drain(stream))).isEqualTo(TASK_STATE_CANCELED);
            }
        }

        private List<ClientEvent> runToTheEnd(AgentCard card) throws Exception {
            try (var stream = client.send(card, delegationMessage(), headers)) {
                return drain(stream);
            }
        }

        private static String awaitWorking(AgentStream stream) throws Exception {
            while (true) {
                var event = stream.next(Duration.ofSeconds(10)).orElseThrow();
                if (event instanceof TaskUpdateEvent update && update.getUpdateEvent() instanceof TaskStatusUpdateEvent status
                        && status.status().state() == TASK_STATE_WORKING) {
                    return status.taskId();
                }
            }
        }

        private static List<ClientEvent> drain(AgentStream stream) throws Exception {
            var events = new ArrayList<ClientEvent>();
            while (true) {
                var event = stream.next(Duration.ofSeconds(10));
                if (event.isEmpty()) {
                    return events;
                }
                events.add(event.get());
                if (lastState(events) instanceof TaskState state && state.isFinal()) {
                    return events;
                }
            }
        }

        private static Message delegationMessage() {
            var request = Map.of("capability", "Summarize the release notes", "payload", Map.of("name", "Order a lamp"),
                    "timeoutSeconds", 900);
            return new Message(ROLE_USER, List.of(new DataPart(request)), randomUUID().toString(), null, null, null, null, null);
        }

        private static DispatchedTask dispatched(TaskStatus status, List<Artifact> artifacts) {
            return new DispatchedTask("task-1", "agent-1", mock(AgentCard.class), "remote-1", status, artifacts);
        }

        private static @Nullable TaskState lastState(List<ClientEvent> events) {
            return lastStatus(events) == null ? null : lastStatus(events).state();
        }

        private static String lastStatusText(List<ClientEvent> events) {
            var status = lastStatus(events);
            return status == null ? "" : A2aAgentClient.statusTextOf(status);
        }

        private static @Nullable TaskStatus lastStatus(List<ClientEvent> events) {
            TaskStatus status = null;
            for (var event : events) {
                if (event instanceof TaskUpdateEvent update && update.getUpdateEvent() instanceof TaskStatusUpdateEvent statusUpdate) {
                    status = statusUpdate.status();
                }
            }
            return status;
        }

        private static List<Artifact> artifactsOf(List<ClientEvent> events) {
            var artifacts = new ArrayList<Artifact>();
            for (var event : events) {
                if (event instanceof TaskUpdateEvent update && update.getUpdateEvent() instanceof TaskArtifactUpdateEvent artifactUpdate) {
                    artifacts.add(artifactUpdate.artifact());
                }
            }
            return artifacts;
        }
    }

    private static OrchestratorServer routesServer(int port, Map<String, String> environment, AgentExecutionResource agentExecution) {
        var variables = new HashMap<>(environment);
        variables.put("PORT", String.valueOf(port));
        var config = startableWith(variables);
        return serving(config, mock(DashboardAuth.class), new DelegationRoutes(() -> agentExecution, config));
    }

    private static HttpResponse<String> sendUnchecked(int port, String method, String path, @Nullable String key) {
        try {
            return send(port, method, path, key);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<String> send(int port, String method, String path, @Nullable String key)
            throws IOException, InterruptedException {
        var body = "POST".equals(method) ? HttpRequest.BodyPublishers.ofString("{}") : HttpRequest.BodyPublishers.noBody();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path))).method(method, body);
        if (key != null) {
            request.header("X-API-Key", key);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

}
