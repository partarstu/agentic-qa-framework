// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import io.javalin.Javalin;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.quaia.ApiTestAgent;
import org.quaia.ApiTestAgentConfig;
import org.quaia.context.ApiContext;
import org.quaia.core.AbstractServer;
import org.quaia.core.a2a.AbstractAgentExecutor;
import org.quaia.core.a2a.AgentExecutionResource;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ChatModelEventListener;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.telemetry.GenAiAttributes;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.integration.A2aTestClient;
import org.quaia.core.integration.A2aTestClient.SseStream;
import org.quaia.core.utils.LogCapture;
import org.quaia.core.integration.RequestCaptureExtension;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import org.quaia.core.utils.JsonMappers;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.integration.ApiAgentIntegrationTest.buildAgent;
import static org.quaia.integration.ApiAgentIntegrationTest.newSmokeConfig;
import static org.quaia.integration.ApiAgentIntegrationTest.result;
import static org.quaia.integration.ApiAgentIntegrationTest.sendGet;

/**
 * Full-stack integration test closing the seam the other suites leave open: {@link ApiAgentIntegrationTest} calls
 * {@code executeTestCase()} directly and {@code CoreA2aIntegrationTest} drives the transport against a recording executor
 * stand-in. Here one request travels the whole production path — HTTP → {@link AgentExecutionResource} → an
 * {@link AbstractAgentExecutor} → the real {@code ApiTestAgent} with real tools → WireMock — with only the LLM
 * (a {@link FakeChatModel}). The DI-produced {@code ApiAgentExecutor}
 * (a thin pass-through with its own unit test) is deliberately not bootstrapped: wiring the Avaje request scopes
 * would drag {@code ModelFactory} into the test for little extra signal.
 */
@Tag("integration")
@ExtendWith(RequestCaptureExtension.class)
@DisplayName("API agent - full-stack A2A transport-to-agent integration")
class ApiAgentA2aIntegrationTest {

    private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(5);
    private static final String AGENT_NAME = "api-full-stack-smoke-agent";

    private static WireMockServer wireMock;

    private ApiTestAgentConfig config;
    private LogCapture logCapture;
    private FakeChatModel model;
    private Javalin server;
    private A2aTestClient client;
    /** Makes the sub-agent providers throw, which is how a real run reaches the agent's outer failure path. */
    private boolean failSubAgentCreation;
    private GenAiMetrics metrics = new GenAiMetrics(OpenTelemetry.noop(), "org.quaia");
    private BudgetManager budgetManager;

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(wireMockConfig().dynamicPort());
        wireMock.start();
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        config = newSmokeConfig();
        lenient().when(config.getModelName()).thenReturn("openai:scripted-model");
        lenient().when(config.telemetry()).thenReturn(new TelemetrySettings(null,
                null,
                ModelPricing.fromJson("""
                {"scripted-model": {"input": 1.0, "output": 2.0, "cacheRead": 0.1, "cacheWrite": 1.25}}""")));
        budgetManager = new BudgetManager(config);
        logCapture = mock(LogCapture.class);
        failSubAgentCreation = false;
        lenient().when(logCapture.getLogs()).thenReturn(List.of());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    @Test
    @DisplayName("The finished task carries an agentUsage artifact and records one metric data point per operation and token type")
    void finishedTaskReportsItsTokenUsage() {
        wireMock.stubFor(get(urlEqualTo("/ping")).willReturn(aResponse().withStatus(200).withBody("pong")));
        var step = new TestStep("Send a GET request to /ping", List.of(), "Status is 200");
        var testCase = new TestCase("Token usage", List.of(), List.of(), List.of(step));
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/ping"), result(true, "Received status 200"));
        // The real listener of the test-step action operation, so the run accounts for its tokens exactly as in production.
        var metricReader = InMemoryMetricReader.create();
        try (var meterProvider = SdkMeterProvider.builder().registerMetricReader(metricReader).build()) {
            metrics = new GenAiMetrics(OpenTelemetrySdk.builder().setMeterProvider(meterProvider).build(), "org.quaia");
            model = new FakeChatModel(FakeChatModel.ofSequence(script),
                    List.of(new ChatModelEventListener(budgetManager, metrics, "execute_test_step", "openai",
                            "scripted-model", null)));
            startServer();

            try (SseStream stream = client.openSse(streamBody(testCase), null)) {
                assertThat(stream.await(inState("TASK_STATE_COMPLETED"), STREAM_TIMEOUT)).isPresent();

                // The step costs one model call per invocation, so the artifact carries the sum over all of them.
                assertThat(combine(stream)).contains("agentUsage");
                assertThat(decodedFileParts(stream)).anySatisfy(usage -> assertThat(usage).contains("\"operation\":\"execute_test_step\"")
                        .contains("\"modelName\":\"scripted-model\"").containsPattern("\"costUsd\":[0-9]")
                        .containsPattern("\"inputTokens\":[1-9][0-9]*").containsPattern("\"outputTokens\":[1-9][0-9]*"));
            }

            var dataPoints = metricReader.collectAllMetrics().stream()
                    .filter(metric -> metric.getName().equals("gen_ai.client.token.usage"))
                    .flatMap(metric -> metric.getHistogramData().getPoints().stream())
                    .toList();
            assertThat(dataPoints)
                    .as("one data point per token type of the task's only operation, recorded once the task is over")
                    .hasSize(4)
                    .allSatisfy(point -> {
                        assertThat(point.getAttributes().get(GenAiAttributes.OPERATION_NAME)).isEqualTo("invoke_agent");
                        assertThat(point.getAttributes().get(GenAiAttributes.AGENT_OPERATION)).isEqualTo("execute_test_step");
                        assertThat(point.getAttributes().get(GenAiAttributes.AGENT_NAME)).isEqualTo(AGENT_NAME);
                        assertThat(point.getCount()).isEqualTo(1);
                    })
                    .extracting(point -> point.getAttributes().get(GenAiAttributes.TOKEN_TYPE))
                    .containsExactlyInAnyOrder("input", "output", "cache_read", "cache_creation");
        }
    }

    @Test
    @DisplayName("An execution that throws still streams the captured logs to the caller")
    void throwingExecutionStillStreamsCapturedLogs() {
        var step = new TestStep("Send a GET request to /ping", List.of(), "Status is 200");
        var testCase = new TestCase("Full stack failure", List.of(), List.of(), List.of(step));
        when(logCapture.getLogs()).thenReturn(List.of("captured line before the failure"));
        // No sub-agent can be produced, so the exception escapes the step loop and hits the agent's outer failure path.
        failSubAgentCreation = true;
        model = new FakeChatModel(FakeChatModel.ofSequence(userText -> List.of()));
        startServer();

        try (SseStream stream = client.openSse(streamBody(testCase), null)) {
            assertThat(stream.await(inState("TASK_STATE_COMPLETED"), STREAM_TIMEOUT))
                    .as("the run must still produce a result rather than a bare task failure").isPresent();

            String allEvents = combine(stream);
            assertThat(allEvents).contains("agentExecutionResult").contains("\\\"testExecutionStatus\\\":\\\"ERROR\\\"")
                    .contains("Unexpected error during test case execution")
                    .contains("execution_logs_full_stack_failure.log");
            assertThat(decodedFileParts(stream))
                    .as("the logs captured before the failure must reach the caller")
                    .anySatisfy(content -> assertThat(content).contains("captured line before the failure"));
        }
    }

    /**
     * Decodes the base64 file parts of the protobuf-JSON stream, where a {@code FileWithBytes} part is serialized as {@code raw},
     * {@code filename} and {@code mediaType} instead of the Java record's component names.
     */
    private static List<String> decodedFileParts(@NotNull SseStream stream) {
        var decoded = new ArrayList<String>();
        stream.received().forEach(event -> collectDecodedBytes(event, decoded));
        return decoded;
    }

    private static void collectDecodedBytes(@NotNull JsonNode node, @NotNull List<String> decoded) {
        var raw = node.get("raw");
        if (raw != null && raw.isTextual()) {
            try {
                decoded.add(new String(Base64.getDecoder().decode(raw.asText()), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException _) {
                // Not a base64 payload - nothing of interest to decode at this node.
            }
        }
        node.forEach(child -> collectDecodedBytes(child, decoded));
    }

    private void startServer() {
        int port = findFreePort();
        lenient().when(config.getStartPort()).thenReturn(port);
        lenient().when(config.getHost()).thenReturn("localhost");
        lenient().when(config.getAuthToken()).thenReturn(Optional.empty());

        AgentExecutionResource resource = new AgentExecutionResource(ScriptedApiAgentExecutor::new, () -> agentCard());
        initialize(resource);
        server = new AbstractServer(resource, config).start();
        client = new A2aTestClient("http://localhost:" + port);
    }

    private static AgentCard agentCard() {
        return AgentCard.builder()
                .name(AGENT_NAME)
                .description("Full-stack smoke-test agent")
                .version("1.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .extendedAgentCard(false)
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost")))
                .build();
    }

    /**
     * Runs the resource's {@code @PostConstruct} initializer, which the DI container invokes in production. The hook is
     * package-private, so it is called reflectively here rather than relaxing its visibility purely for the test.
     */
    private static void initialize(@NotNull AgentExecutionResource resource) {
        try {
            var init = AgentExecutionResource.class.getDeclaredMethod("init");
            init.setAccessible(true);
            init.invoke(resource);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not initialize the AgentExecutionResource under test", e);
        }
    }

    private static Predicate<JsonNode> inState(@NotNull String state) {
        return result -> stateOf(result).equals(state);
    }

    /** Reads the task state out of whichever streaming event kind ({@code statusUpdate} or {@code task}) carries it. */
    private static String stateOf(@NotNull JsonNode result) {
        JsonNode statusUpdate = result.path("statusUpdate");
        if (!statusUpdate.isMissingNode()) {
            return statusUpdate.path("status").path("state").asText("");
        }
        return result.path("task").path("status").path("state").asText("");
    }

    private static String combine(@NotNull SseStream stream) {
        return stream.received().stream().map(JsonNode::toString).reduce("", (left, right) -> left + right);
    }

    // The test case travels as the data part of the message, as the orchestrator sends it.
    private static String streamBody(@NotNull TestCase testCase) {
        return ("{\"jsonrpc\":\"2.0\",\"method\":\"SendStreamingMessage\",\"params\":{\"message\":{\"messageId\":\"msg-1\"," +
                "\"role\":\"ROLE_USER\",\"parts\":[{\"data\":%s}]}},\"id\":1}").formatted(JsonMappers.toJsonWithoutNulls(testCase));
    }

    private static int findFreePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("Could not find a free port", e);
        }
    }

    /**
     * A thin stand-in for the production {@code ApiAgentExecutor}: it hand-wires the same real {@code ApiTestAgent}
     * graph as {@link ApiAgentIntegrationTest#buildAgent}, but around a {@link TestExecutionContext} carrying the transport's
     * streaming emitter, so step/final events flow to the SSE client.
     */
    private final class ScriptedApiAgentExecutor extends AbstractAgentExecutor {
        private ScriptedApiAgentExecutor() {
            super(budgetManager, ApiAgentA2aIntegrationTest.this.metrics, AGENT_NAME, config);
        }

        @Override
        protected @NotNull TestExecutionResult executeTestCase(@NotNull TestCase testCase, @NotNull StreamingEventEmitter eventEmitter) {
            var executionContext = new TestExecutionContext(eventEmitter);
            var apiContext = new ApiContext(config);
            if (failSubAgentCreation) {
                return new ApiTestAgent(config, executionContext, logCapture,
                        () -> { throw new IllegalStateException("no precondition agent available"); },
                        () -> { throw new IllegalStateException("no test step agent available"); })
                        .executeTestCase(testCase);
            }
            return buildAgent(model, config, budgetManager, apiContext, executionContext, logCapture).executeTestCase(testCase);
        }
    }
}
