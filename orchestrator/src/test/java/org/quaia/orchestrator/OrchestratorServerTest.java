// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.langchain4j.model.chat.ChatModel;
import io.avaje.inject.BeanScope;
import io.javalin.config.JavalinConfig;
import io.javalin.http.UnauthorizedResponse;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.JavalinAppFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.orchestrator.OrchestratorServer.BackgroundLoop;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.dashboard.DashboardAuth;
import org.quaia.orchestrator.dashboard.DashboardStateMaintenance;
import org.quaia.orchestrator.dashboard.StreamingHub;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.javalin.http.HttpStatus.NOT_FOUND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;

class OrchestratorServerTest {
    private static final String API_KEY = "smoke-api-key";
    private static final String WORKFLOW_PATH = "/execute-tests";

    private final AtomicInteger workflowCalls = new AtomicInteger();
    private final DashboardAuth dashboardAuth = mock(DashboardAuth.class);
    private final DashboardStateMaintenance dashboardState = mock(DashboardStateMaintenance.class);
    private final StreamingHub streamingHub = mock(StreamingHub.class);
    private OrchestratorServer server;

    private record ProjectRequest(@NotNull String projectKey) {
        ProjectRequest {
            if (projectKey.isBlank()) {
                throw new IllegalArgumentException("projectKey must not be blank");
            }
        }
    }

    private final RouteGroup testRoutes = (JavalinConfig config) -> {
        config.routes.post(WORKFLOW_PATH, context -> {
            workflowCalls.incrementAndGet();
            context.result(requestBody(context, ProjectRequest.class).projectKey());
        });
        config.routes.get("/failing/status", _ -> {
            throw new HttpFailure(NOT_FOUND, "No registered agent can execute task 'x'.");
        });
        config.routes.get("/failing/runtime", _ -> {
            throw new IllegalArgumentException("unexpected");
        });
        config.routes.get("/failing/state", _ -> {
            throw new IllegalStateException("not ready");
        });
        config.routes.get("/failing/unauthorized", _ -> {
            throw new UnauthorizedResponse();
        });
    };

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void apiKey_shouldLetTheWorkflowRouteRun_whenTheKeyIsCorrect() throws Exception {
        var port = start(Map.of("ORCHESTRATOR_API_KEY", API_KEY));

        var response = post(port, WORKFLOW_PATH, "{\"projectKey\": \"PROJ\"}", API_KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("PROJ");
    }

    @ParameterizedTest
    @CsvSource(nullValues = "NONE", value = {"NONE", "''", "wrong-key"})
    void apiKey_shouldRefuseWith401_whenTheKeyIsMissingOrWrong(@Nullable String key) throws Exception {
        var port = start(Map.of("ORCHESTRATOR_API_KEY", API_KEY));

        var response = post(port, WORKFLOW_PATH, "{\"projectKey\": \"PROJ\"}", key);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Unauthorized: Invalid API Key\"}");
        assertThat(workflowCalls).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({"'', true", "' ', true", "'', false"})
    void apiKey_shouldRefuseEveryRequestWith503AndLogIt_whenNoKeyIsConfigured(String configuredKey, boolean sendsKey) throws Exception {
        var port = start(Map.of("ORCHESTRATOR_API_KEY", configuredKey));
        var response = new AtomicReference<HttpResponse<String>>();

        var messages = loggedMessagesOf("org.quaia.core.InboundCredentialCheck", () ->
                response.set(postQuietly(port, WORKFLOW_PATH, "{\"projectKey\": \"PROJ\"}", sendsKey ? API_KEY : null)));

        assertThat(response.get().statusCode()).isEqualTo(503);
        assertThat(response.get().body()).isEqualTo("{\"detail\":\"Server authentication is not configured.\"}");
        assertThat(messages).containsExactly("ORCHESTRATOR_API_KEY is not configured; rejecting request to protected endpoint.");
        assertThat(workflowCalls).hasValue(0);
    }

    @Test
    void apiKey_shouldBeCheckedBeforeTheBody() throws Exception {
        var port = start(Map.of("ORCHESTRATOR_API_KEY", API_KEY));

        assertThat(post(port, WORKFLOW_PATH, "{not json", null).statusCode()).isEqualTo(401);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{not json | Unexpected character",
            "null | The body must be a JSON object",
            "{\"projectKey\": 7} | Cannot coerce",
            "{\"projectKey\": \" \"} | projectKey must not be blank"})
    void malformedBody_shouldBeAnswered422WithTheReason_beforeAnyWork(String body, String expectedReason) throws Exception {
        var port = start(Map.of("ORCHESTRATOR_API_KEY", API_KEY));

        var response = post(port, WORKFLOW_PATH, body, API_KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).startsWith("{\"detail\":\"%s".formatted(expectedReason));
    }

    @Test
    void failureMapping_shouldAnswerAFailureWithItsStatusAndDetail() throws Exception {
        var port = start(Map.of());

        var response = get(port, "/failing/status");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).isEqualTo("{\"detail\":\"No registered agent can execute task 'x'.\"}");
    }

    @Test
    void failureMapping_shouldAnswer500AndLogTheFailure_forAnyOtherException() throws Exception {
        var port = start(Map.of());

        var messages = loggedMessagesOf(JavalinAppFactory.class, () -> {
            var response = getQuietly(port, "/failing/runtime");
            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).isEqualTo("{\"detail\":\"Internal Server Error\"}");
            assertThat(response.headers().firstValue("Content-Type")).get().asString().startsWith("application/json");
        });

        assertThat(messages).containsExactly("The request GET /failing/runtime failed");
    }

    @Test
    void illegalState_shouldAnswer500_whenTheResponseIsNotCommitted() throws Exception {
        var port = start(Map.of());

        var response = get(port, "/failing/state");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Internal Server Error\"}");
    }

    @Test
    void failureMapping_shouldLeaveAnHttpResponseExceptionToJavalin_soThatItKeepsItsStatus() throws Exception {
        var port = start(Map.of());

        var response = get(port, "/failing/unauthorized");

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void unknownRoute_shouldStayNotFound() throws Exception {
        var port = start(Map.of());

        assertThat(get(port, "/no-such-route").statusCode()).isEqualTo(404);
    }

    @Test
    void sourceOffer_shouldAnswerTheAgplOfferWithoutAuthentication() throws Exception {
        var port = start(Map.of("ORCHESTRATOR_API_KEY", API_KEY));

        var response = get(port, "/api/source");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("""
                {"name":"QuAIA","copyright":"Copyright (C) 2025-2026 Taras Paruta","license":"AGPL-3.0-only",\
                "licenseUrl":"https://www.gnu.org/licenses/agpl-3.0.html",\
                "sourceUrl":"https://github.com/partarstu/agentic-qa-framework"}""");
    }

    @Test
    void startAndStop_shouldLogTheLifecycleLines_andStopServing() throws Exception {
        var port = freePort();
        var config = new OrchestratorConfig(environment(Map.of("PORT", String.valueOf(port))));

        var messages = loggedMessagesOf(OrchestratorServer.class, () -> {
            server = new OrchestratorServer(config, dashboardAuth, List.of(testRoutes), dashboardState, streamingHub, List.of());
            server.start();
            assertThat(getQuietly(port, "/api/source").statusCode()).isEqualTo(200);
            server.close();
        });

        assertThat(messages).containsExactly("Orchestrator starting up...", "Orchestrator shutting down.");
        assertThatThrownBy(() -> get(port, "/api/source")).isInstanceOf(ConnectException.class);
        server = null;
    }

    @Test
    void startAndStop_shouldRestoreTheDashboardStateBeforeStartingUp_andDrainTheDashboardStreamsAfterStopping() {
        var logged = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(OrchestratorServer.class);
        var linesAtTheRestore = new AtomicReference<List<String>>();
        var linesAtTheDrain = new AtomicReference<List<String>>();
        doAnswer(_ -> linesAtTheRestore.getAndSet(messagesOf(logged))).when(dashboardState).start();
        doAnswer(_ -> linesAtTheDrain.getAndSet(messagesOf(logged))).when(streamingHub).shutdown();
        logged.start();
        logger.addAppender(logged);
        try {
            server = new OrchestratorServer(new OrchestratorConfig(environment(Map.of("PORT", String.valueOf(freePort())))), dashboardAuth,
                    List.of(testRoutes), dashboardState, streamingHub, List.of());
            server.start();
            server.close();
        } finally {
            logger.detachAppender(logged);
        }

        assertThat(linesAtTheRestore.get()).isEmpty();
        assertThat(linesAtTheDrain.get()).containsExactly("Orchestrator starting up...", "Orchestrator shutting down.");
        server = null;
    }

    @Test
    void start_shouldStartEveryBackgroundLoopInItsOrder_beforeItServes() {
        var port = freePort();
        var startedLoops = new ArrayList<String>();
        var servedWhenStarted = new ArrayList<Boolean>();
        List<BackgroundLoop> loops = List.of(new RecordingLoop("discovery", startedLoops, servedWhenStarted, port),
                new RecordingLoop("recovery", startedLoops, servedWhenStarted, port));

        server = new OrchestratorServer(new OrchestratorConfig(environment(Map.of("PORT", String.valueOf(port)))), dashboardAuth, List.of(testRoutes),
                dashboardState, streamingHub, loops);
        server.start();

        assertThat(startedLoops).containsExactly("discovery", "recovery");
        assertThat(servedWhenStarted).containsOnly(false);
        assertThat(getQuietly(port, "/api/source").statusCode()).isEqualTo(200);
    }

    @Test
    void start_shouldRefuseAnInsecureDashboardLogin_beforeAnythingStarts() {
        var port = freePort();
        var loop = mock(BackgroundLoop.class);
        var refusal = new IllegalStateException("DASHBOARD_PASSWORD_HASH is not a valid bcrypt hash.");
        doThrow(refusal).when(dashboardAuth).validateConfiguration();
        server = new OrchestratorServer(new OrchestratorConfig(environment(Map.of("PORT", String.valueOf(port)))), dashboardAuth, List.of(testRoutes),
                dashboardState, streamingHub, List.of(loop));

        assertThatThrownBy(server::start).isSameAs(refusal);
        verifyNoInteractions(dashboardState, loop);
        assertThatThrownBy(() -> get(port, "/api/source")).isInstanceOf(ConnectException.class);
        server = null;
    }

    private record RecordingLoop(String name, List<String> startedLoops, List<Boolean> servedWhenStarted, int port)
            implements BackgroundLoop {
        @Override
        public void start() {
            startedLoops.add(name);
            servedWhenStarted.add(isServing(port));
        }

        @Override
        public void close() {
        }

        private static boolean isServing(int port) {
            try {
                get(port, "/api/source");
                return true;
            } catch (IOException | InterruptedException _) {
                return false;
            }
        }
    }

    @Test
    void everyRoute_shouldBeRegisteredInTheModulesScope_andRefuseARequestWithoutItsFields() throws Exception {
        var routes = List.of("POST /execute-tests", "POST /execute-test");
        var port = freePort();
        var config = startableWith(Map.of("PORT", String.valueOf(port), "ORCHESTRATOR_API_KEY", API_KEY, "AGENT_DISCOVERY_PORTS", ""));
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), any(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        try (var scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                .bean(ModelFactory.class, modelFactory).build()) {
            scope.get(OrchestratorServer.class).start();

            for (var route : routes) {
                var method = route.substring(0, route.indexOf(' '));
                var path = route.substring(route.indexOf(' ') + 1);
                var body = "POST".equals(method) ? HttpRequest.BodyPublishers.ofString("{}") : HttpRequest.BodyPublishers.noBody();
                var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path.replace("{agentId}", "a-1"))))
                        .header("X-API-Key", API_KEY).method(method, body);

                var response = send(request);

                assertThat(response.statusCode()).as(route).isEqualTo(422);
                assertThat(response.body()).as(route).contains("\"detail\":").contains("is required");
            }
            var dashboard = send(HttpRequest.newBuilder(URI.create("http://localhost:%d/api/dashboard/summary".formatted(port))).GET());
            assertThat(dashboard.statusCode()).isEqualTo(401);
            assertThat(dashboard.body()).isEqualTo("{\"detail\":\"Not authenticated\"}");
        }
    }

    private int start(Map<String, String> environment) {
        var port = freePort();
        var variables = new HashMap<>(environment);
        variables.put("PORT", String.valueOf(port));
        server = new OrchestratorServer(new OrchestratorConfig(environment(variables)), dashboardAuth, List.of(testRoutes), dashboardState, streamingHub,
                List.of());
        server.start();
        return port;
    }

    private static List<String> messagesOf(ListAppender<ILoggingEvent> logged) {
        return logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static HttpResponse<String> post(int port, String path, String body, @Nullable String apiKey) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path)))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (apiKey != null) {
            request.header("X-API-Key", apiKey);
        }
        return send(request);
    }

    private static HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path))).GET());
    }

    private static HttpResponse<String> postQuietly(int port, String path, String body, @Nullable String apiKey) {
        try {
            return post(port, path, body, apiKey);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<String> getQuietly(int port, String path) {
        try {
            return get(port, path);
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
