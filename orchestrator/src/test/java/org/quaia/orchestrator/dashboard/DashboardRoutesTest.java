// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncOutcome;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer;
import org.quaia.orchestrator.agents.AgentDiscovery;
import org.quaia.orchestrator.agents.AgentDiscovery.DiscoveryReport;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.dashboard.DashboardAuth.LoginRateLimiter;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;
import static org.quaia.orchestrator.TestOrchestratorServers.serving;

class DashboardRoutesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    // The password of the login that TestOrchestratorConfig#startableWith configures.
    private static final String PASSWORD = "a".repeat(71);
    private static final String LOGIN_BODY = "{\"username\": \"smoke\", \"password\": \"%s\"}".formatted(PASSWORD);
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final List<String> BEARER_ROUTES = List.of("GET /api/auth/verify", "GET /api/dashboard/summary",
            "GET /api/dashboard/agents", "GET /api/dashboard/tasks", "GET /api/dashboard/errors", "GET /api/dashboard/rag-sync-status",
            "GET /api/dashboard/logs", "POST /api/dashboard/discovery", "POST /api/dashboard/stream-token");

    @TempDir
    private Path workDirectory;

    private final int port = freePort();
    private final AgentRegistry registry = new AgentRegistry();
    private final DashboardStateStore stateStore = mock(DashboardStateStore.class);
    private final TaskHistory tasks = new TaskHistory(stateStore);
    private final ErrorHistory errors = new ErrorHistory(stateStore);
    private final DashboardLogBuffer logBuffer = new DashboardLogBuffer(stateStore);
    private final SyncOutcomeStore syncOutcomes = mock(SyncOutcomeStore.class);
    private final AgentDiscovery discovery = mock(AgentDiscovery.class);
    private final StreamingHub hub = new StreamingHub();
    private OrchestratorConfig config;
    private DashboardAuth auth;
    private DashboardService service;
    private DashboardStreams streams;
    private OrchestratorServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
            streams.close();
            service.close();
        }
    }

    private void start(@Nullable Path staticRoot, Map<String, String> environment) {
        var settings = new HashMap<>(Map.of("PORT", String.valueOf(port), "MODEL_NAME", "anthropic:claude-haiku-5-5"));
        settings.putAll(environment);
        config = startableWith(settings);
        auth = new DashboardAuth(config, InstantSource.system(), new LoginRateLimiter(config));
        service = new DashboardService(config, registry, tasks, errors, logBuffer, syncOutcomes, InstantSource.system(),
                DashboardService.SYNC_STATUS_WAIT);
        streams = new DashboardStreams(registry, tasks, hub);
        var root = staticRoot == null ? workDirectory.resolve("no-static") : staticRoot;
        server = serving(config, auth, new DashboardRoutes(auth, service, streams, discovery, root));
        server.start();
    }

    private void start() {
        start(null, Map.of());
    }

    private String bearerToken() {
        return auth.createToken("smoke").accessToken();
    }

    private HttpResponse<String> send(String method, String path, @Nullable String body, Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path)))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> authorizedGet(String path) throws Exception {
        return send("GET", path, null, Map.of("Authorization", "Bearer %s".formatted(bearerToken())));
    }

    @Test
    void login_shouldAnswerABearerToken_forTheConfiguredCredentials() throws Exception {
        start();

        var response = send("POST", "/api/auth/login", LOGIN_BODY, Map.of());

        assertThat(response.statusCode()).isEqualTo(200);
        var body = JSON.readTree(response.body());
        assertThat(fieldNames(body)).containsExactly("accessToken", "tokenType", "expiresAt");
        assertThat(body.path("tokenType").asText()).isEqualTo("bearer");
        assertThat(auth.verifyToken(body.path("accessToken").asText())).contains("smoke");
    }

    @Test
    void login_shouldRefuseWith401_wrongCredentials() throws Exception {
        start();

        var response = send("POST", "/api/auth/login", "{\"username\": \"smoke\", \"password\": \"wrong\"}", Map.of());

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Invalid username or password\"}");
    }

    @Test
    void login_shouldRefuseWith429AndTheSecondsToWait_beyondTheAttemptsOfTheWindow() throws Exception {
        start(null, Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "2"));
        send("POST", "/api/auth/login", "{\"username\": \"smoke\", \"password\": \"wrong\"}", Map.of());
        send("POST", "/api/auth/login", LOGIN_BODY, Map.of());

        var response = send("POST", "/api/auth/login", LOGIN_BODY, Map.of());

        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Too many login attempts. Please wait before trying again.\"}");
        assertThat(response.headers().firstValue("Retry-After")).hasValueSatisfying(seconds ->
                assertThat(Integer.parseInt(seconds)).isBetween(58, 60));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{\"username\": \"smoke\"}", "{\"username\": \"smoke\", \"password\": 42}"})
    void login_shouldRefuseWith422_aMalformedBody_withoutUsingUpAnAttempt(String body) throws Exception {
        start(null, Map.of("LOGIN_RATE_LIMIT_ATTEMPTS", "1"));

        var refused = send("POST", "/api/auth/login", body, Map.of());

        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(send("POST", "/api/auth/login", LOGIN_BODY, Map.of()).statusCode()).isEqualTo(200);
    }

    @Test
    void logoutAndVerify_shouldAnswerTheirMessages_verifyNamingTheTokensUser() throws Exception {
        start();

        var logout = send("POST", "/api/auth/logout", null, Map.of());
        var verify = authorizedGet("/api/auth/verify");

        assertThat(logout.statusCode()).isEqualTo(200);
        assertThat(logout.body()).isEqualTo("{\"message\":\"Logged out successfully\"}");
        assertThat(verify.statusCode()).isEqualTo(200);
        assertThat(verify.body()).isEqualTo("{\"valid\":true,\"username\":\"smoke\"}");
    }

    @Test
    void bearerRoutes_shouldRefuseWith401AndTheChallenge_withoutAToken() throws Exception {
        start();

        for (var route : BEARER_ROUTES) {
            var response = send(methodOf(route), pathOf(route), null, Map.of());

            assertThat(response.statusCode()).as(route).isEqualTo(401);
            assertThat(response.body()).as(route).isEqualTo("{\"detail\":\"Not authenticated\"}");
            assertThat(response.headers().firstValue("WWW-Authenticate")).as(route).contains("Bearer");
        }
        verifyNoInteractions(discovery, syncOutcomes);
    }

    @Test
    void bearerRoutes_shouldRefuseWith401_anExpiredToken() throws Exception {
        start();
        var expired = new DashboardAuth(config, () -> Instant.now().minus(Duration.ofDays(2)), new LoginRateLimiter(config))
                .createToken("smoke").accessToken();

        for (var route : BEARER_ROUTES) {
            var response = send(methodOf(route), pathOf(route), null, Map.of("Authorization", "Bearer %s".formatted(expired)));

            assertThat(response.statusCode()).as(route).isEqualTo(401);
            assertThat(response.body()).as(route).isEqualTo("{\"detail\":\"Invalid or expired token\"}");
        }
    }

    @Test
    void summary_shouldAnswerTheFigures_asCamelCaseJson() throws Exception {
        start();
        tasks.add(TaskRecord.started("t1", "agent-1", "Agent", "task", TaskStatus.RUNNING, Instant.now()));

        var response = authorizedGet("/api/dashboard/summary");

        assertThat(response.statusCode()).isEqualTo(200);
        var body = JSON.readTree(response.body());
        assertThat(fieldNames(body)).containsExactly("agentsTotal", "agentsAvailable", "agentsBusy", "agentsBroken", "tasksRunning",
                "tasksCompleted", "tasksFailed", "tasksTotal", "errorsTotal", "tokensTotal", "costUsdTotal",
                "orchestratorStartTime", "uptimeSeconds", "currentTime", "orchestratorModel", "orchestratorVersion");
        assertThat(body.path("tasksRunning").asInt()).isEqualTo(1);
        assertThat(body.path("costUsdTotal").isNull()).isTrue();
        assertThat(body.path("orchestratorModel").asText()).isEqualTo("anthropic:claude-haiku-5-5");
    }

    @Test
    void agents_shouldAnswerEveryAgent_withCamelCaseFieldsAndItsStreamingAndPushNotificationFlags() throws Exception {
        start();
        registry.registerOrRefresh("http://agent-host:8001", AgentCard.builder()
                .name("Agent").description("d").version("1.0.0")
                .capabilities(AgentCapabilities.builder().streaming(true).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://agent-host:8001")))
                .build());

        var agent = JSON.readTree(authorizedGet("/api/dashboard/agents").body()).get(0);

        assertThat(fieldNames(agent)).containsExactly("id", "name", "version", "description", "url", "status", "capabilities",
                "runningTasks", "taskCapacity", "brokenReason", "stuckTaskId");
        assertThat(fieldNames(agent.path("capabilities"))).containsExactly("streaming", "pushNotifications");
        assertThat(agent.path("capabilities").path("streaming").asBoolean()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"/api/dashboard/tasks, 100", "/api/dashboard/errors, 50"})
    void limits_shouldBeAcceptedUpToTheirMaximum_andRefusedWith422Beyond(String path, int maximum) throws Exception {
        start();

        assertThat(authorizedGet("%s?limit=%d".formatted(path, maximum)).statusCode()).isEqualTo(200);
        var refused = authorizedGet("%s?limit=%d".formatted(path, maximum + 1));
        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(refused.body()).isEqualTo("{\"detail\":\"limit must be at most %d\"}".formatted(maximum));
    }

    @Test
    void limits_shouldBeCheckedOnlyAfterTheToken() throws Exception {
        start();

        assertThat(send("GET", "/api/dashboard/tasks?limit=101", null, Map.of()).statusCode()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/dashboard/tasks?limit=abc", "/api/dashboard/errors?limit=", "/api/dashboard/logs?offset=1.5",
            "/api/dashboard/logs?limit=x"})
    void wholeNumbers_shouldRefuseAnyOtherTextWith422(String path) throws Exception {
        start();

        assertThat(authorizedGet(path).statusCode()).isEqualTo(422);
    }

    @Test
    void tasks_shouldAnswerTheNewestWithTheDefaultLimit_withoutAgentLogs() throws Exception {
        start();
        for (int index = 0; index < 55; index++) {
            tasks.add(new TaskRecord("t%d".formatted(index), "agent-1", "Agent", "task", TaskStatus.COMPLETED, Instant.now(), null, null,
                    List.of("line"), null, null));
        }

        var listed = JSON.readTree(authorizedGet("/api/dashboard/tasks").body());

        assertThat(listed).hasSize(50);
        assertThat(listed.get(0).path("taskId").asText()).isEqualTo("t54");
        assertThat(listed.get(0).has("agentLogs")).isFalse();
    }

    @Test
    void logs_shouldPassTheFilterAndThePageToTheService() throws Exception {
        start();
        tasks.add(new TaskRecord("t1", "agent-1", "Agent", "task", TaskStatus.COMPLETED, Instant.now(), null, null,
                List.of(logLine("2026-01-06T16:20:30+00:00", "INFO", "one"), logLine("2026-01-06T16:20:31+00:00", "ERROR", "two"),
                        logLine("2026-01-06T16:20:32+00:00", "ERROR", "three")), null, null));
        logBuffer.restore(List.of(new LogEntry("o1", "2026-01-06T16:20:30", "INFO", "orchestrator", "own", null, null, null)));

        var page = JSON.readTree(authorizedGet("/api/dashboard/logs?taskId=t1&level=error&limit=1&offset=1").body());
        var own = JSON.readTree(authorizedGet("/api/dashboard/logs").body());

        assertThat(page).extracting(entry -> entry.path("id").asText()).containsExactly("t1:2");
        assertThat(own).extracting(entry -> entry.path("id").asText()).containsExactly("o1");
    }

    @Test
    void ragSyncStatus_shouldAnswerTheStoredOutcomes() throws Exception {
        start();
        when(syncOutcomes.all()).thenReturn(List.of(new SyncOutcome("jira", "jira:PROJ", SyncStatus.COMPLETED, 2, "done", null, "x")));

        var response = authorizedGet("/api/dashboard/rag-sync-status");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()))
                .isEqualTo(JSON.readTree("""
                        [{"syncType": "jira", "scope": "jira:PROJ", "status": "completed", "processedCount": 2, "message": "done",
                          "startedAt": null, "updatedAt": "x", "stale": false}]"""));
    }

    @Test
    void manualDiscovery_shouldAnswerTheDiscoveryReport() throws Exception {
        start();
        when(discovery.runManually()).thenReturn(new DiscoveryReport("2 agents reachable, 1 unreachable agents removed", 2, 1));

        var response = send("POST", "/api/dashboard/discovery", null, Map.of("Authorization", "Bearer %s".formatted(bearerToken())));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("""
                {"message":"2 agents reachable, 1 unreachable agents removed","reachable":2,"removed":1}""");
    }

    @Test
    void streamToken_shouldAnswerAShortLivedToken_forAnAuthenticatedUser() throws Exception {
        start();

        var response = send("POST", "/api/dashboard/stream-token", null, Map.of("Authorization", "Bearer %s".formatted(bearerToken())));

        assertThat(response.statusCode()).isEqualTo(200);
        var body = JSON.readTree(response.body());
        assertThat(fieldNames(body)).containsExactly("streamToken", "expiresAt");
        assertThat(body.path("streamToken").asText()).hasSize(43);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/dashboard/stream", "/api/dashboard/agents/agent-1/stream"})
    void streams_shouldRefuseWith422WithoutAToken_andWith401AnUnknownOne(String path) throws Exception {
        start();

        var missing = send("GET", path, null, Map.of("Accept", "text/event-stream"));
        var unknown = send("GET", "%s?streamToken=bogus-token".formatted(path), null, Map.of("Accept", "text/event-stream"));

        assertThat(missing.statusCode()).isEqualTo(422);
        assertThat(missing.body()).isEqualTo("{\"detail\":\"streamToken is required\"}");
        assertThat(unknown.statusCode()).isEqualTo(401);
        assertThat(unknown.body()).isEqualTo("{\"detail\":\"Invalid or expired stream token\"}");
    }

    @Test
    void globalStream_shouldOpenWithTheSnapshot_forAStreamTokenWithoutABearerToken() throws Exception {
        start();

        var event = firstEventOf("/api/dashboard/stream?streamToken=%s".formatted(streams.mint().streamToken()));

        assertThat(event).containsExactly("event: snapshot", "data: {\"version\":1,\"agents\":[],\"runningTasks\":[]}");
    }

    @Test
    void agentStream_shouldOpenWithAHeartbeat() throws Exception {
        start();

        var event = firstEventOf("/api/dashboard/agents/agent-1/stream?streamToken=%s".formatted(streams.mint().streamToken()));

        assertThat(event).containsExactly("event: heartbeat", "data: {}");
    }

    private List<String> firstEventOf(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path)))
                .header("Accept", "text/event-stream").GET().build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofLines());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(type).startsWith("text/event-stream"));
        var lines = new ArrayList<String>();
        try (var body = response.body()) {
            var iterator = body.iterator();
            while (iterator.hasNext()) {
                var line = iterator.next();
                if (line.isEmpty()) {
                    break;
                }
                lines.add(line);
            }
        }
        return lines;
    }

    private Path staticRoot() throws IOException {
        var root = Files.createDirectories(workDirectory.resolve("static"));
        Files.writeString(root.resolve("index.html"), "<html>dashboard</html>");
        Files.writeString(root.resolve("licenses.md"), "# Licences");
        Files.writeString(Files.createDirectories(root.resolve("assets")).resolve("app.js"), "console.log('ui');");
        Files.writeString(workDirectory.resolve("secret.env"), "SECRET=1");
        return root;
    }

    @ParameterizedTest
    @CsvSource({"/, <html>dashboard</html>", "/assets/app.js, console.log('ui');", "/licenses.md, # Licences",
            "/agents/agent-1, <html>dashboard</html>", "/api, <html>dashboard</html>", "/index.html, <html>dashboard</html>"})
    void staticUi_shouldServeTheFilesOfTheRoot_andTheIndexPageForEveryOtherPath(String path, String body) throws Exception {
        start(staticRoot(), Map.of());

        var response = send("GET", path, null, Map.of("Accept", "text/html"));

        assertThat(response.statusCode()).as(path).isEqualTo(200);
        assertThat(response.body()).as(path).isEqualTo(body);
    }

    @ParameterizedTest
    @CsvSource({"/api/unknown, API endpoint not found", "/api/dashboard/unknown, API endpoint not found", "/assets/missing.js, Not Found",
            "/assets, Not Found"})
    void staticUi_shouldAnswer404_forAnUnknownApiRouteOrAsset(String path, String detail) throws Exception {
        start(staticRoot(), Map.of());

        var response = send("GET", path, null, Map.of());

        assertThat(response.statusCode()).as(path).isEqualTo(404);
        assertThat(response.body()).as(path).isEqualTo("{\"detail\":\"%s\"}".formatted(detail));
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/html", "*/*"})
    void staticUi_shouldAnswerTheApi404_forAnUnknownApiPath_whateverTheRequestAccepts(String accepted) throws Exception {
        start(staticRoot(), Map.of());

        for (var path : List.of("/api/unknown", "/api/dashboard/unknown/deeper")) {
            var response = send("GET", path, null, Map.of("Accept", accepted));

            assertThat(response.statusCode()).as(path).isEqualTo(404);
            assertThat(response.body()).as(path).isEqualTo("{\"detail\":\"API endpoint not found\"}");
        }
        assertThat(send("GET", "/api/source", null, Map.of("Accept", accepted)).statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/../secret.env", "/%2e%2e/secret.env", "/assets/../../secret.env", "/..%2fsecret.env"})
    void staticUi_shouldNeverServeAFileOutsideTheRoot(String path) throws Exception {
        start(staticRoot(), Map.of());

        var response = send("GET", path, null, Map.of());

        assertThat(response.body()).doesNotContain("SECRET=1");
    }

    @Test
    void staticUi_shouldBeLeftOut_andSayWhy_whenTheRootIsMissing() throws Exception {
        var messages = loggedMessagesOf(DashboardRoutes.class, () -> start(workDirectory.resolve("missing"), Map.of()));

        assertThat(messages).containsExactly("Dashboard UI static files not found. UI will not be available.");
        assertThat(send("GET", "/", null, Map.of("Accept", "text/html")).statusCode()).isEqualTo(404);
    }

    private static List<String> fieldNames(JsonNode node) {
        var names = new ArrayList<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String methodOf(String route) {
        return route.substring(0, route.indexOf(' '));
    }

    private static String pathOf(String route) {
        return route.substring(route.indexOf(' ') + 1);
    }

    private static String logLine(String timestamp, String level, String message) {
        return "{\"timestamp\": \"%s\", \"level\": \"%s\", \"logger\": \"a\", \"message\": \"%s\"}".formatted(timestamp, level, message);
    }
}
