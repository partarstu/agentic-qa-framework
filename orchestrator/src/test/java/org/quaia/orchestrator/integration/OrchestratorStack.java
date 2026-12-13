// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.common.FatalStartupException;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.avaje.inject.BeanScope;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.AgentCardProducer;
import org.quaia.core.a2a.AgentCardProducer.AgentSkillDeclaration;
import org.quaia.core.a2a.AgentCardProducer.CardDeclaration;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.integration.A2aAgentDouble;
import org.quaia.core.integration.A2aAgentDouble.CardInfo;
import org.quaia.core.integration.QdrantDouble;
import org.quaia.core.integration.RagSyncServiceDouble;
import org.quaia.core.integration.SmokeSeed;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.integration.WireMockDouble;
import org.quaia.core.integration.XrayDouble;
import org.quaia.core.integration.ZephyrDouble;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer;
import org.quaia.orchestrator.reporting.TestReporter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.a2a.AgentCardProducer.subAgentLines;
import static org.quaia.core.a2a.AgentCardProducer.taskCapacityExtension;
import static org.quaia.core.a2a.TaskEvents.textFile;
import static org.quaia.core.integration.A2aAgentDouble.completedWith;
import static org.quaia.core.integration.A2aAgentDouble.inTask;
import static org.quaia.core.integration.A2aAgentDouble.logUpdate;
import static org.quaia.core.integration.A2aAgentDouble.resultUpdate;
import static org.quaia.core.integration.A2aAgentDouble.textArtifactUpdate;
import static org.quaia.core.integration.A2aAgentDouble.usageUpdate;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;

/**
 * The orchestrator started from its real bean scope with the settings of the QuAIA e2e stack, against the doubles of Qdrant, Zephyr,
 * the local sync service and five A2A agents on consecutive ports, which its discovery finds; its model calls are answered by scripts
 * that read every value they return from the request, and the reports go to a recorder instead of the Allure command line.
 */
final class OrchestratorStack implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String API_KEY = "smoke-api-key";
    static final String INTERNAL_API_KEY = "smoke-internal-key";
    static final String PROJECT_KEY = "HARNESS";
    static final String STORY_KEY = SmokeSeed.STORY_KEY;
    static final String SPACE_KEY = SmokeSeed.SPACE_KEY;
    static final String EXECUTABLE_TEST_CASE_KEY = SmokeSeed.EXECUTABLE_TEST_CASE_KEY;
    static final String EXECUTABLE_TEST_CASE_TYPE = SmokeSeed.EXECUTABLE_TEST_CASE_TYPE;
    private static final String ORCHESTRATOR_VERSION = "8.8-smoke";
    private static final String TEST_ENVIRONMENT_LABEL = "Smoke Test Environment";
    static final String REVIEW_AGENT = "Requirements Review Agent";
    static final String DESIGN_AGENT = "Test Case Design Agent";
    private static final String INCIDENT_AGENT = "Incident Creation Agent";
    static final String EXECUTION_AGENT = "Smoke API Test Executor";
    static final String EXECUTION_AGENT_VERSION = "9.9-smoke";
    private static final String EXECUTION_LOGS_FILE = "execution_logs_smoke_test_case.log";
    // The skill the stack's execution agent declares, by which the multi-agent routing finds it for a test type.
    private static final AgentSkillDeclaration EXECUTION_SKILL = new AgentSkillDeclaration("smoke-api-test-execution",
            "API Test Execution", "Executes automated API and integration test cases and reports their results.");
    private static final List<String> EXECUTION_AGENT_SUB_AGENT_LINES = subAgentLines(new LinkedHashMap<>(Map.of("Test Step Action Agent",
            "qwen:smoke-step-model")));
    static final String NOTES_AGENT = "Smoke Release Notes Agent";
    private static final List<String> AGENTS = List.of(REVIEW_AGENT, DESIGN_AGENT, INCIDENT_AGENT, EXECUTION_AGENT, NOTES_AGENT);
    private static final List<String> TEXT_MODE = List.of("text");
    private static final List<String> JSON_MODE = List.of("application/json");
    private static final int NOTES_AGENT_CAPACITY = 4;
    private static final long INCIDENT_ID = 10042;
    static final String AGENT_USAGE = """
            {"modelName": "smoke-notes-model", "inputTokens": 2100, "outputTokens": 100, "totalTokens": 2200, \
            "cacheReadTokens": 200, "requests": 2, "toolCalls": 0, "costUsd": null, "operations": [{"operation": \
            "summarize_sections", "modelName": "smoke-notes-model", "requests": 1, "uncachedInputTokens": 1000, \
            "cacheReadTokens": 200, "cacheWriteTokens": 0, "outputTokens": 60, "toolCalls": 0, "costUsd": null}, {"operation": \
            "summarize_release", "modelName": "smoke-notes-model", "requests": 1, "uncachedInputTokens": 900, \
            "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 40, "toolCalls": 0, "costUsd": null}]}""";
    static final String DESIGN_RESULT = """
            {"llmComments": "", "testCaseKeys": ["HARNESS-T1"], "iterations": 1, "stopReason": "converged", "changes": []}""";
    static final String ROUTING = "select_agent";
    private static final String MODEL_NAME = "qwen:smoke-mock";
    private static final String DASHBOARD_USER = "smoke";
    private static final String DASHBOARD_PASSWORD = "smoke-pass";
    private static final String DASHBOARD_PASSWORD_HASH = "$2b$12$OZG8i8zm/ulUkJ7mqIBqwekJNMXG5Ia.6rOTr0Oqb/1tPFZs1IWNW";
    private static final String MULTI_ROUTING = "select_agents";
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);
    private static final int PORT_RANGE_ATTEMPTS = 5;
    private static final Pattern AGENT_ENTRY =
            Pattern.compile("(?m)^- ID: (?<id>[^,]+), Name: (?<name>[^,]+), (?<card>.*), Availability: (?<availability>.+)$");
    private static final Pattern TASK_DESCRIPTION = Pattern.compile("Target task description: \"(?<task>.*)\"\\.");
    private static final Pattern EXECUTION_TEST_TYPE = Pattern.compile("\\(type: (?<type>\\w+)\\)|following label: (?<label>\\w+)");
    private static final Map<String, String> AGENTS_BY_TASK = Map.of("Review the Jira user story", REVIEW_AGENT,
            "Design test cases", DESIGN_AGENT, "Create incident report", INCIDENT_AGENT, "Execution of test case", EXECUTION_AGENT,
            "Summarize the release notes", NOTES_AGENT);

    final QdrantDouble qdrant = new QdrantDouble();
    final ZephyrDouble zephyr = new ZephyrDouble();
    final XrayDouble xray = new XrayDouble();
    final RagSyncServiceDouble ragSync = new RagSyncServiceDouble();
    final Map<String, A2aAgentDouble> agents;
    private final List<List<TestCaseRun>> reports = new CopyOnWriteArrayList<>();
    private final Map<String, List<ChatRequest>> modelRequests = new ConcurrentHashMap<>();
    private final Map<String, ModelSettings> modelSettings = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private final Path staticRoot;
    private final boolean ownsStaticRoot;
    private final OrchestratorConfig config;
    private final TestManagementSystem testManagementSystem;
    private BeanScope scope;
    private OrchestratorServer server;
    private String bearerToken;

    /** The test management system the orchestrator reads its test cases from and reports to. */
    enum TestManagementSystem {
        ZEPHYR, XRAY
    }

    /** A dashboard or webhook answer: its status, its headers' values by name and its body. */
    record Answer(int status, Map<String, List<String>> headers, String body) {
        JsonNode json() {
            try {
                return JSON.readTree(body);
            } catch (IOException e) {
                throw new UncheckedIOException("Not JSON: %s".formatted(body), e);
            }
        }
    }

    OrchestratorStack() {
        this(TestManagementSystem.ZEPHYR);
    }

    OrchestratorStack(TestManagementSystem testManagementSystem) {
        this(testManagementSystem, Map.of());
    }

    /** A stack whose orchestrator runs with these settings on top of the stack's own. */
    OrchestratorStack(Map<String, String> settings) {
        this(TestManagementSystem.ZEPHYR, settings);
    }

    private OrchestratorStack(TestManagementSystem testManagementSystem, Map<String, String> settings) {
        this.testManagementSystem = testManagementSystem;
        SmokeSeed.storeTestCases(zephyr);
        agents = startAgents();
        staticRoot = staticRootNextToTheClasses();
        ownsStaticRoot = !Files.exists(staticRoot);
        if (ownsStaticRoot) {
            writeDashboardFiles();
        }
        var environment = stackEnvironment();
        environment.putAll(settings);
        config = new OrchestratorConfig(environment(environment));
        startOrchestrator();
        ragSync.onEachCompletedRun(this::storeCompletedOutcome);
        awaitAgents();
    }

    /** The orchestrator's base URL. */
    String url() {
        return "http://localhost:%d".formatted(config.getStartPort());
    }

    /** Stops the orchestrator and starts it again from a fresh bean scope on the same settings and doubles, as a redeployment does. */
    void restartOrchestrator() {
        server.close();
        scope.close();
        startOrchestrator();
    }

    Answer webhook(String path, Object body) {
        return post(path, Map.of("X-API-Key", API_KEY), body);
    }

    Answer dashboard(String pathAndQuery) {
        return send(HttpRequest.newBuilder(URI.create(url() + pathAndQuery)).header("Authorization", "Bearer %s".formatted(token())).GET());
    }

    Answer post(String path, Map<String, String> headers, Object body) {
        var request = HttpRequest.newBuilder(URI.create(url() + path)).header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(jsonOf(body)));
        headers.forEach(request::header);
        return send(request);
    }

    Answer get(String path) {
        return send(HttpRequest.newBuilder(URI.create(url() + path)).GET());
    }

    Answer login(String password) {
        return post("/api/auth/login", Map.of(), Map.of("username", DASHBOARD_USER, "password", password));
    }

    String token() {
        if (bearerToken == null) {
            var answer = login(DASHBOARD_PASSWORD);
            if (answer.status() != 200) {
                throw new IllegalStateException("The dashboard login failed: %d %s".formatted(answer.status(), answer.body()));
            }
            bearerToken = answer.json().path("accessToken").asText();
        }
        return bearerToken;
    }

    /** The dashboard's agent of the name. */
    JsonNode agentNamed(String name) {
        return dashboard("/api/dashboard/agents").json().valueStream().filter(agent -> agent.path("name").asText().equals(name))
                .findFirst().orElseThrow(() -> new AssertionError("The agent %s is not registered".formatted(name)));
    }

    /** Runs the manual discovery, which registers new agents and takes over the changed cards of known idle ones. */
    Answer discover() {
        return post("/api/dashboard/discovery", Map.of("Authorization", "Bearer %s".formatted(token())), Map.of());
    }

    /** From now on the execution agent serves a card of the version whose skill has these tags besides the common one. */
    void serveExecutionAgentCard(String version, List<String> skillTags) {
        var executionAgent = agents.get(EXECUTION_AGENT);
        executionAgent.serveCard(cardOf(EXECUTION_AGENT, URI.create(executionAgent.baseUrl()).getPort(), version, skillTags));
    }

    /** From now on the execution agent answers each message with its failed execution report only after the delay. */
    void answerExecutionsAfter(Duration delay) {
        agents.get(EXECUTION_AGENT).answerWith(inNewTask(executionAnswer()), delay);
    }

    List<JsonNode> tasks() {
        return dashboard("/api/dashboard/tasks?limit=100").json().valueStream().toList();
    }

    List<ChatRequest> modelRequestsOf(String operation) {
        return modelRequests.getOrDefault(operation, List.of());
    }

    ModelSettings modelSettingsOf(String operation) {
        return requireNonNull(modelSettings.get(operation), "No model of the operation %s was created".formatted(operation));
    }

    @Override
    public void close() {
        server.close();
        scope.close();
        http.close();
        Stream.concat(Stream.of(qdrant, zephyr, xray, ragSync), agents.values().stream()).forEach(WireMockDouble::close);
        if (ownsStaticRoot) {
            deleteRecursively(staticRoot);
        }
    }

    private void startOrchestrator() {
        TestReporter reporter = reports::add;
        scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                .bean(ModelFactory.class, scriptedModelFactory()).bean(TestReporter.class, reporter).build();
        server = scope.get(OrchestratorServer.class);
        server.start();
    }

    private Map<String, String> stackEnvironment() {
        var firstAgentPort = agents.values().stream().mapToInt(agent -> URI.create(agent.baseUrl()).getPort()).min().orElseThrow();
        int port = freePort();
        var environment = new HashMap<>(Map.ofEntries(
                Map.entry("PORT", String.valueOf(port)),
                // The delegation card names the address the agents reach the orchestrator at.
                Map.entry("ORCHESTRATOR_URL", "http://localhost:%d".formatted(port)),
                Map.entry("ORCHESTRATOR_VERSION", ORCHESTRATOR_VERSION),
                Map.entry("TEST_ENVIRONMENT_LABEL", TEST_ENVIRONMENT_LABEL),
                Map.entry("AGENT_DISCOVERY_HOSTS", "http://localhost"),
                Map.entry("AGENT_DISCOVERY_PORTS", "%d-%d".formatted(firstAgentPort, firstAgentPort + agents.size() - 1)),
                Map.entry("ORCHESTRATOR_API_KEY", API_KEY),
                Map.entry("DASHBOARD_USERNAME", DASHBOARD_USER),
                Map.entry("DASHBOARD_PASSWORD_HASH", DASHBOARD_PASSWORD_HASH),
                Map.entry("DASHBOARD_JWT_SECRET", "smoke-jwt-secret"),
                Map.entry("DASHBOARD_PERSISTENCE_ENABLED", "true"),
                Map.entry("QDRANT_DASHBOARD_COLLECTION_NAME", "dashboard_state"),
                Map.entry("QDRANT_URL", qdrant.baseUrl()),
                Map.entry("PROMPT_INJECTION_CHECK_ENABLED", "false"),
                Map.entry("MODEL_NAME", MODEL_NAME),
                Map.entry("ORCHESTRATOR_THINKING_LEVEL", "none"),
                Map.entry("RAG_SYNC_SERVICE_URL", ragSync.baseUrl()),
                Map.entry("INTERNAL_SERVICE_API_KEY", INTERNAL_API_KEY)));
        environment.putAll(switch (testManagementSystem) {
            case ZEPHYR -> Map.of("TEST_MANAGEMENT_SYSTEM", "zephyr", "ZEPHYR_BASE_URL", zephyr.baseUrl(), "ZEPHYR_API_TOKEN", "smoke-token");
            // The Xray client requires the Jira settings, though an execution never calls Jira.
            case XRAY -> Map.of("TEST_MANAGEMENT_SYSTEM", "xray", "XRAY_BASE_URL", xray.baseUrl(), "XRAY_CLIENT_ID", "smoke-client",
                    "XRAY_CLIENT_SECRET", "smoke-secret", "JIRA_URL", xray.baseUrl(), "JIRA_USERNAME", "smoke@example.com",
                    "JIRA_API_TOKEN", "smoke-jira-token");
        });
        return environment;
    }

    private Map<String, A2aAgentDouble> startAgents() {
        var started = agentsOnConsecutivePorts();
        started.get(REVIEW_AGENT).answerEachMessage(_ -> inNewTask(completedWith(
                logUpdate(REVIEW_AGENT, "Reviewing the user story.", "Posted the review comment."))));
        started.get(DESIGN_AGENT).answerEachMessage(_ -> inNewTask(completedWith(textArtifactUpdate("result", DESIGN_RESULT))));
        started.get(INCIDENT_AGENT).answerEachMessage(_ -> inNewTask(completedWith(textArtifactUpdate("incidentCreationResult", """
                {"llmComments": "", "incidentId": %d, "incidentKey": "HARNESS-42", "duplicates": []}""".formatted(INCIDENT_ID)))));
        started.get(EXECUTION_AGENT).answerEachMessage(_ -> inNewTask(executionAnswer()));
        started.get(NOTES_AGENT).answerEachMessage(_ -> inNewTask(completedWith(usageUpdate(AGENT_USAGE),
                A2aAgentDouble.artifactUpdate("agentExecutionResult", Map.of("items", List.of(), "aggregations", List.of())))));
        return Map.copyOf(started);
    }

    // A probed port can be taken as the local port of an outgoing connection before the double binds it, so a lost range is retried.
    private static Map<String, A2aAgentDouble> agentsOnConsecutivePorts() {
        for (int attempt = 1; ; attempt++) {
            int firstPort = consecutiveFreePorts(AGENTS.size());
            var started = new ConcurrentHashMap<String, A2aAgentDouble>();
            try {
                for (int index = 0; index < AGENTS.size(); index++) {
                    var name = AGENTS.get(index);
                    int port = firstPort + index;
                    var card = cardOf(name, port);
                    var agent = A2aAgentDouble.onPort(port, new CardInfo(card.name(), card.description(), card.version(), card.skills()));
                    started.put(name, agent);
                    agent.serveCard(card);
                }
                return started;
            } catch (FatalStartupException e) {
                started.values().forEach(WireMockDouble::close);
                if (attempt == PORT_RANGE_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    private static List<StreamingEventKind> executionAnswer() {
        return completedWith(logUpdate(EXECUTION_AGENT, "Executing the test case."), resultUpdate(SmokeSeed.failedExecutionReport(),
                textFile("text/plain", EXECUTION_LOGS_FILE, "Executing the test case.")));
    }

    private static List<StreamingEventKind> inNewTask(List<StreamingEventKind> events) {
        return inTask(UUID.randomUUID().toString(), events);
    }

    // Every agent's card is built by the builder the agents themselves use, at the double's port.
    private static AgentCard cardOf(String name, int port) {
        return cardOf(name, port, name.equals(EXECUTION_AGENT) ? EXECUTION_AGENT_VERSION : "1.0.0", List.of());
    }

    private static AgentCard cardOf(String name, int port, String version, List<String> skillTags) {
        var cardConfig = mock(AgentConfig.class);
        when(cardConfig.getModelName()).thenReturn(MODEL_NAME);
        when(cardConfig.getAgentVersion()).thenReturn(version);
        when(cardConfig.getExternalUrl()).thenReturn("http://localhost:%d".formatted(port));
        return AgentCardProducer.agentCard(cardConfig, declarationOf(name, skillTags));
    }

    private static CardDeclaration declarationOf(String name, List<String> skillTags) {
        return switch (name) {
            case EXECUTION_AGENT -> new CardDeclaration(name, new AgentSkillDeclaration(EXECUTION_SKILL.id(), EXECUTION_SKILL.name(),
                    EXECUTION_SKILL.description(), skillTags), EXECUTION_AGENT_SUB_AGENT_LINES, TEXT_MODE, TEXT_MODE, List.of());
            case NOTES_AGENT -> new CardDeclaration(name, skillOf(name), List.of(), JSON_MODE, JSON_MODE,
                    List.of(taskCapacityExtension(NOTES_AGENT_CAPACITY)));
            default -> CardDeclaration.of(name, skillOf(name));
        };
    }

    private static AgentSkillDeclaration skillOf(String name) {
        return new AgentSkillDeclaration(name.toLowerCase(Locale.ROOT).replace(' ', '-'), name, "The skill of %s".formatted(name));
    }

    private ModelFactory scriptedModelFactory() {
        var factory = mock(ModelFactory.class);
        when(factory.getModel(anyString(), eq(MODEL_NAME), any())).thenAnswer(invocation -> {
            String operation = invocation.getArgument(0);
            modelSettings.put(operation, invocation.getArgument(2));
            var requests = modelRequests.computeIfAbsent(operation, _ -> new CopyOnWriteArrayList<>());
            ChatModelListener recorder = new ChatModelListener() {
                @Override
                public void onRequest(ChatModelRequestContext context) {
                    requests.add(context.chatRequest());
                }
            };
            return new GenAiModel(new FakeChatModel((userText, _, _) -> answerOf(operation, userText), List.of(recorder)));
        });
        return factory;
    }

    private static ScriptedToolCall answerOf(String operation, String userText) {
        return switch (operation) {
            case ROUTING -> {
                var name = agentNameFor(userText);
                yield toolCall("selectAgent", Map.of("decision", Map.of("agentId", agentIdOf(userText, name),
                        "justification", "The %s has the skill the task needs.".formatted(name))));
            }
            case MULTI_ROUTING -> {
                var ids = availableExecutionAgentIds(userText);
                var justification = ids.isEmpty() ? "No available agent declares a skill for the task." : "";
                yield toolCall("endExecutionAndGetFinalResult", Map.of("result", Map.of("ids", ids, "justification", justification)));
            }
            default -> throw new IllegalStateException("No script for the model operation %s".formatted(operation));
        };
    }

    private static String agentNameFor(String userText) {
        return AGENTS_BY_TASK.entrySet().stream().filter(entry -> userText.contains(entry.getKey())).map(Map.Entry::getValue)
                .findFirst().orElseThrow(() -> new IllegalStateException("No agent fits the routed task: %s".formatted(userText)));
    }

    private static String agentIdOf(String userText, String agentName) {
        return AGENT_ENTRY.matcher(userText).results().filter(agent -> agent.group("name").strip().equals(agentName))
                .map(agent -> agent.group("id").strip()).findFirst()
                .orElseThrow(() -> new IllegalStateException("The routing request lists no agent %s: %s".formatted(agentName, userText)));
    }

    // An available agent fits an execution task when its card names test execution and the task's test type.
    private static List<String> availableExecutionAgentIds(String userText) {
        var task = TASK_DESCRIPTION.matcher(userText).results().map(match -> match.group("task")).findFirst().orElse("");
        var testType = EXECUTION_TEST_TYPE.matcher(task).results()
                .map(match -> Objects.requireNonNullElse(match.group("type"), match.group("label"))).findFirst();
        if (testType.isEmpty()) {
            return List.of();
        }
        var typeWord = Pattern.compile("\\b%s\\b".formatted(Pattern.quote(testType.get())), Pattern.CASE_INSENSITIVE);
        return AGENT_ENTRY.matcher(userText).results()
                .filter(agent -> agent.group("availability").strip().equals("available"))
                .filter(agent -> {
                    var description = "%s, %s".formatted(agent.group("name"), agent.group("card"));
                    return description.toLowerCase(Locale.ROOT).contains("test execution") && typeWord.matcher(description).find();
                })
                .map(agent -> agent.group("id").strip()).toList();
    }

    private void storeCompletedOutcome(String source, JsonNode request) {
        var scopeId = Stream.of("projectKey", "spaceKey", "driveId").map(field -> request.path(field).asText(""))
                .filter(value -> !value.isEmpty()).findFirst().orElseThrow();
        new SyncOutcomeStore(scope.get(MetadataRecords.class)).write(new SyncScope(source, scopeId), SyncStatus.COMPLETED,
                "Sync completed.", 1, source);
    }

    // The discovery finds an agent only through a probe of its port, so the stack waits as the e2e suite does for its stack.
    private void awaitAgents() {
        var deadline = Instant.now().plus(READY_TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            discover();
            var registered = dashboard("/api/dashboard/agents").json().valueStream().map(agent -> agent.path("name").asText()).toList();
            if (registered.containsAll(agents.keySet())) {
                return;
            }
            sleepBriefly();
        }
        throw new IllegalStateException("Not every agent of the stack was registered within %s".formatted(READY_TIMEOUT));
    }

    private Answer send(HttpRequest.Builder request) {
        try {
            var response = http.send(request.timeout(CALL_TIMEOUT).build(), BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.headers().map(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling the orchestrator", e);
        }
    }

    // The orchestrator serves its UI from the directory next to its classes, as the image places the built UI next to the jar.
    private void writeDashboardFiles() {
        try {
            Files.createDirectories(staticRoot.resolve("assets"));
            Files.writeString(staticRoot.resolve("index.html"), """
                    <!doctype html><html><head><script type="module" crossorigin src="/assets/index-smoke.js"></script></head>
                    <body><div id="root"></div></body></html>""");
            Files.writeString(staticRoot.resolve("assets").resolve("index-smoke.js"), "document.title = 'QuAIA';");
            Files.writeString(staticRoot.resolve("licenses.md"), "# Licenses\n\n## react - 19.3.0 (MIT)\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path staticRootNextToTheClasses() {
        try {
            return Path.of(OrchestratorServer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).resolveSibling("static");
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteRecursively(Path root) {
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted((first, second) -> second.compareTo(first)).toList()) {
                Files.delete(path);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int consecutiveFreePorts(int count) {
        for (int attempt = 0; attempt < 20; attempt++) {
            int first = freePort();
            if (first + count <= 65_535 && Stream.iterate(first, port -> port + 1).limit(count).allMatch(OrchestratorStack::isFree)) {
                return first;
            }
        }
        throw new IllegalStateException("No %d consecutive free ports were found".formatted(count));
    }

    private static boolean isFree(int port) {
        try (var _ = new ServerSocket(port)) {
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    static String jsonOf(Object value) {
        try {
            return value instanceof String text ? text : JSON.writeValueAsString(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static JsonNode readJson(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void sleepBriefly() {
        try {
            Thread.sleep(Duration.ofMillis(200));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting", e);
        }
    }
}
