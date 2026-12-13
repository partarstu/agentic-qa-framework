// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.avaje.inject.BeanScope;
import io.javalin.Javalin;
import org.jetbrains.annotations.Nullable;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.core.AbstractServer;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ChatModelEventListener;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.integration.A2aAgentDouble;
import org.quaia.core.integration.A2aTestClient;
import org.quaia.core.integration.DocumentConversionDouble;
import org.quaia.core.integration.EmbeddingServiceDouble;
import org.quaia.core.integration.JiraRestDouble;
import org.quaia.core.integration.JiraRestDouble.CustomFieldValue;
import org.quaia.core.integration.QdrantDouble;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.Script;
import org.quaia.core.integration.SmokeSeed;
import org.quaia.core.utils.JsonMappers;
import org.quaia.core.integration.WireMockDouble;
import org.quaia.core.integration.ZephyrDouble;
import org.quaia.core.telemetry.GenAiMetrics;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.core.integration.A2aTestClient.messageStreamRequest;
import static org.quaia.core.model.ScreenedModels.screenedByThePromptGuard;
import static org.quaia.integration.DesignScripts.ADDITIONAL_FIELD_IDS;
import static org.quaia.integration.DesignScripts.BUSINESS_RULE;
import static org.quaia.integration.DesignScripts.INDEXED_TEST_CASES;
import static org.quaia.integration.DesignScripts.STORY;
import static org.quaia.integration.DesignScripts.STORY_COMMENT;
import static org.quaia.integration.DesignScripts.STORY_KEY;
import static org.quaia.integration.DesignScripts.scriptOf;

/**
 * The design agent started from its real bean scope with the stack's settings, against the test doubles of Jira, Zephyr, Qdrant, the
 * embedding service and the orchestrator's delegation endpoint, with the models of every operation scripted and recorded.
 */
final class DesignAgentStack implements AutoCloseable {
    private BudgetManager budgetManager;
    static final String AUTH_TOKEN = "smoke-token";
    static final String INTERNAL_SERVICE_API_KEY = "smoke-internal-key";
    static final String MODEL_NAME = "qwen:smoke-mock";
    static final String COMPLETED = "TASK_STATE_COMPLETED";
    static final String TEST_CASES_COLLECTION = "test_cases";
    static final String DOCX_ATTACHMENT_NAME = "reset-flow.docx";
    static final String XLSX_ATTACHMENT_NAME = "reset-limits.xlsx";
    static final String MAIN_OPERATION = "design_test_cases (lead)";
    static final String DESIGN_TASK_TEXT = "Design test cases for Jira user story %s".formatted(STORY_KEY);
    private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(5);
    // The prompt overrides the stack mounts for the agent, relative to the module directory the tests run in.
    private static final Path STACK_PROMPT_OVERRIDES = Path.of("src", "test", "resources", "prompt_overrides");

    final JiraRestDouble jiraRest = new JiraRestDouble();
    final ZephyrDouble zephyr = new ZephyrDouble();
    final QdrantDouble qdrant = new QdrantDouble();
    final EmbeddingServiceDouble embeddingService = new EmbeddingServiceDouble();
    final DocumentConversionDouble documentConversion = new DocumentConversionDouble();
    final A2aAgentDouble orchestrator = A2aAgentDouble.delegationEndpoint();
    private final Map<String, List<ChatRequest>> modelRequests = new ConcurrentHashMap<>();
    private final Map<String, List<ModelSettings>> modelSettings = new ConcurrentHashMap<>();
    private final @Nullable CountDownLatch designsStarted;
    private final Map<String, Script> furtherScripts;
    private final TestCaseDesignAgentConfig config;
    private final BeanScope agent;
    private final Javalin server;
    private final A2aTestClient client;

    DesignAgentStack() {
        this(Map.of(), null);
    }

    /**
     * The stack with further settings of the agent; with a latch, every design's first request of the main model counts it down and
     * then waits until it reached zero, so that the designs reach their models at the same time.
     */
    DesignAgentStack(Map<String, String> extraEnvironment, @Nullable CountDownLatch designsStarted) {
        this(extraEnvironment, designsStarted, Map.of());
    }

    /** The stack with further settings of the agent and the scripts of further models, by their operation. */
    DesignAgentStack(Map<String, String> extraEnvironment, @Nullable CountDownLatch designsStarted, Map<String, Script> furtherScripts) {
        this.designsStarted = designsStarted;
        this.furtherScripts = Map.copyOf(furtherScripts);
        describeTheStory();
        SmokeSeed.attachToStory(jiraRest);
        jiraRest.attach(STORY_KEY, DOCX_ATTACHMENT_NAME, "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "docx bytes".getBytes(UTF_8));
        jiraRest.attach(STORY_KEY, XLSX_ATTACHMENT_NAME, "application/octet-stream", "xlsx bytes".getBytes(UTF_8));
        qdrant.storePoints(TEST_CASES_COLLECTION, INDEXED_TEST_CASES);
        var port = freePort();
        var environment = new HashMap<>(Map.ofEntries(
                Map.entry("PORT", String.valueOf(port)),
                Map.entry("AGENT_HOST", "localhost"),
                Map.entry("AGENT_AUTH_TOKEN", AUTH_TOKEN),
                Map.entry("MODEL_NAME", MODEL_NAME),
                Map.entry("JIRA_URL", jiraRest.baseUrl()),
                Map.entry("JIRA_USERNAME", "smoke"),
                Map.entry("JIRA_API_TOKEN", "jira-token"),
                Map.entry("TEST_MANAGEMENT_SYSTEM", "zephyr"),
                Map.entry("ZEPHYR_BASE_URL", zephyr.baseUrl()),
                Map.entry("ZEPHYR_API_TOKEN", "zephyr-token"),
                Map.entry("QDRANT_URL", qdrant.baseUrl()),
                Map.entry("EMBEDDING_SERVICE_URL", embeddingService.baseUrl()),
                Map.entry("DOCUMENT_CONVERSION_SERVICE_URL", documentConversion.baseUrl()),
                Map.entry("JIRA_ADDITIONAL_FIELD_IDS", String.join(",", DesignScripts.ADDITIONAL_FIELD_IDS)),
                Map.entry("ORCHESTRATOR_URL", orchestrator.baseUrl()),
                Map.entry("INTERNAL_SERVICE_API_KEY", INTERNAL_SERVICE_API_KEY),
                Map.entry("TEST_CASE_DESIGN_MAX_ITERATIONS", "2"),
                Map.entry("PROMPT_OVERRIDES_DIR", STACK_PROMPT_OVERRIDES.toString())));
        environment.putAll(extraEnvironment);
        config = configWith(environment);
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), eq(MODEL_NAME), any())).thenAnswer(invocation -> scriptedModel(
                invocation.getArgument(0), invocation.getArgument(2)));
        budgetManager = new BudgetManager(config);
        agent = BeanScope.builder()
                .bean(TestCaseDesignAgentConfig.class, config)
                .bean(AgentConfig.class, config)
                .bean(BudgetManager.class, budgetManager)
                .bean(ModelFactory.class, modelFactory)
                .build();
        server = agent.get(AbstractServer.class).start();
        client = new A2aTestClient("http://localhost:%d".formatted(port));
    }

    /** Runs the design task the orchestrator sends for the story, its text and its data part, and returns its events. */
    List<JsonNode> runDesign() {
        return run(messageStreamRequest(DESIGN_TASK_TEXT, Map.of("storyKey", STORY_KEY)), COMPLETED);
    }

    /** Streams the request with the agent's token and returns its events up to the terminal state. */
    List<JsonNode> run(String requestBody, String terminalState) {
        return client.runToTheEnd(requestBody, AUTH_TOKEN, terminalState, STREAM_TIMEOUT);
    }

    A2aTestClient client() {
        return client;
    }

    /** The requests of the models of the operation, in the order they were sent. */
    List<ChatRequest> requestsOf(String operation) {
        return modelRequests.getOrDefault(operation, List.of());
    }

    /** The requests of every model of the design. */
    List<ChatRequest> allRequests() {
        return modelRequests.values().stream().flatMap(List::stream).toList();
    }

    /** The settings the models of the operation were created with. */
    List<ModelSettings> settingsOf(String operation) {
        return modelSettings.getOrDefault(operation, List.of());
    }

    static String systemPromptOf(ChatRequest request) {
        return request.messages().stream().filter(SystemMessage.class::isInstance).map(message -> ((SystemMessage) message).text())
                .collect(joining("\n"));
    }

    static String firstUserTextOf(ChatRequest request) {
        return firstUserContentsOf(request).stream()
                .flatMap(content -> content instanceof TextContent text ? Stream.of(text.text()) : Stream.empty())
                .collect(joining("\n"));
    }

    static List<Content> firstUserContentsOf(ChatRequest request) {
        return request.messages().stream()
                .flatMap(message -> message instanceof UserMessage user ? Stream.of(user) : Stream.empty())
                .findFirst()
                .map(UserMessage::contents)
                .orElseThrow();
    }

    @Override
    public void close() {
        server.stop();
        agent.close();
        Stream.of(jiraRest, zephyr, qdrant, embeddingService, documentConversion, orchestrator).forEach(WireMockDouble::close);
    }

    /**
     * The model of the operation records its requests and, like the models of the real factory, its usage under the operation; the factory
     * creates it when the executor is built, after the scope's budget manager.
     */
    private GenAiModel scriptedModel(String operation, ModelSettings settings) {
        modelSettings.computeIfAbsent(operation, _ -> new CopyOnWriteArrayList<>()).add(settings);
        var requests = modelRequests.computeIfAbsent(operation, _ -> new CopyOnWriteArrayList<>());
        var script = gated(operation, furtherScripts.containsKey(operation) ? furtherScripts.get(operation) : scriptOf(operation));
        var model = new FakeChatModel(script, List.of(recorder(requests),
                new ChatModelEventListener(budgetManager, mock(GenAiMetrics.class), operation, "qwen", MODEL_NAME, null)));
        return new GenAiModel(config.promptGuard().checkEnabled() ? screenedByThePromptGuard(model, config) : model);
    }

    private Script gated(String operation, Script script) {
        if (designsStarted == null || !operation.equals(MAIN_OPERATION)) {
            return script;
        }
        return (userText, round, results) -> {
            if (round == 0) {
                designsStarted.countDown();
                awaitOtherDesigns();
            }
            return script.nextCall(userText, round, results);
        };
    }

    private void awaitOtherDesigns() {
        try {
            if (!requireNonNull(designsStarted).await(10, SECONDS)) {
                throw new IllegalStateException("Not every design reached its model while the others ran");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private ChatModelListener recorder(List<ChatRequest> requests) {
        return new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext context) {
                requests.add(context.chatRequest());
            }
        };
    }

    private static TestCaseDesignAgentConfig configWith(Map<String, String> environment) {
        return new TestCaseDesignAgentConfig(environment(environment));
    }

    // Jira answers a read of the story's text with every field the double holds, so a read that kept the comment would show it.
    private void describeTheStory() {
        var story = JsonMappers.fromJson(STORY, JsonNode.class);
        var fields = story.path("fields");
        jiraRest.describe(STORY_KEY, story.path("id").asText(), fields.path("summary").asText(), fields.path("description").asText(),
                List.of(new CustomFieldValue(ADDITIONAL_FIELD_IDS.get(0), "Business rules", BUSINESS_RULE),
                        new CustomFieldValue(ADDITIONAL_FIELD_IDS.get(1), "Release notes", null),
                        new CustomFieldValue("comment", "Comment", Map.of("comments", List.of(Map.of("body", STORY_COMMENT))))));
    }
}
