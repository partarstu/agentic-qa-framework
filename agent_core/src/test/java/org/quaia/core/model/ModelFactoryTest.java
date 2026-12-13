// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.googleai.GeminiThinkingConfig.GeminiThinkingLevel;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig;
import io.opentelemetry.api.OpenTelemetry;
import org.quaia.core.config.ModelProviderSettings;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.model.ModelFactory.ThinkingEffort;
import org.quaia.core.telemetry.GenAiMetrics;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static dev.langchain4j.model.ModelProvider.ANTHROPIC;
import static dev.langchain4j.model.ModelProvider.GOOGLE_AI_GEMINI;
import static dev.langchain4j.model.ModelProvider.GOOGLE_VERTEX_AI_GEMINI;
import static dev.langchain4j.model.chat.request.ToolChoice.REQUIRED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.withEnvironment;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.HIGH;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.MEDIUM;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.NONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class ModelFactoryTest {
    private static final String MINIMAL_CHAT_COMPLETION = """
            {"id": "1", "object": "chat.completion", "created": 0, "model": "Qwen/Qwen3.8-27B",
             "choices": [{"index": 0, "message": {"role": "assistant", "content": "pong"}, "finish_reason": "stop"}]}""";
    // Far below the 60 s the provider clients wait without a timeout of their own.
    private static final Duration UNANSWERED_CALL_BOUND = Duration.ofSeconds(20);
    private static final String MINIMAL_ANTHROPIC_MESSAGE = """
            {"id": "msg_1", "type": "message", "role": "assistant", "model": "claude-haiku-5-5",
             "content": [{"type": "text", "text": "pong"}], "stop_reason": "end_turn",
             "usage": {"input_tokens": 1, "output_tokens": 1}}""";

    private final AgentConfig agentConfig = new AgentConfig();
    private final BudgetManager budgetManager = new BudgetManager(agentConfig);
    private final ModelFactory modelFactory = new ModelFactory(agentConfig, budgetManager, new GenAiMetrics(OpenTelemetry.noop(),
            "org.quaia"));

    @Test
    void shouldGetGoogleModel() {
        GenAiModel model = subAgentModel(modelFactory, agentConfig, "google-gla:gemini-pro");
        assertThat(model).isNotNull();
        assertThat(model.chatModel()).isNotNull();
    }

    @Test
    void shouldGetOpenAiModel() {
        GenAiModel model = subAgentModel(modelFactory, agentConfig, "openai:gpt-5.4");
        assertThat(model).isNotNull();
        assertThat(model.chatModel()).isNotNull();
    }

    @Test
    void shouldGetGroqModel() {
        GenAiModel model = subAgentModel(modelFactory, agentConfig, "groq:mixtral-8x7b");
        assertThat(model).isNotNull();
    }

    @Test
    void shouldGetAnthropicModel() {
        GenAiModel model = subAgentModel(modelFactory, agentConfig, "anthropic:claude-haiku-5-5");
        assertThat(model).isNotNull();
    }

    @Test
    void shouldSendNoTemperatureToAnthropic() {
        var config = spiedConfig();
        when(config.models().temperature()).thenReturn(0.3);
        when(config.models().anthropic().apiKey()).thenReturn("test-key");
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var model = subAgentModel(factory, config, "anthropic:claude-haiku-5-5");

        assertThat(model.chatModel().defaultRequestParameters().temperature()).isNull();
    }

    @Test
    void shouldAskAThinkingClaudeAdaptivelyAtTheConfiguredEffortWithoutForcingATool() throws IOException {
        var config = spiedConfig(Map.of("ANTHROPIC_THINKING_ENABLED", "true", "ANTHROPIC_THINKING_EFFORT", "high"));

        var body = anthropicRequestBodyOf(config);

        assertThat(body.at("/thinking/type").asText()).isEqualTo("adaptive");
        assertThat(body.at("/output_config/effort").asText()).isEqualTo("high");
        assertThat(body.has("tool_choice")).isFalse();
    }

    @Test
    void shouldAskClaudeWithThinkingDisabledAndAForcedToolByDefault() throws IOException {
        var body = anthropicRequestBodyOf(spiedConfig());

        assertThat(body.at("/thinking/type").asText()).isEqualTo("disabled");
        assertThat(body.at("/tool_choice/type").asText()).isEqualTo("any");
        assertThat(body.has("output_config")).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"openai:gpt-test, /v1/chat/completions", "qwen:Qwen/Qwen3.8-27B, /v1/chat/completions",
            "anthropic:claude-haiku-5-5, /v1/messages"})
    void getModel_shouldGiveUpOnACallAfterTheConfiguredRequestTimeout_whenTheProviderDoesNotAnswer(String address, String path)
            throws Exception {
        var answer = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext(path, exchange -> {
            try (exchange) {
                answer.await(UNANSWERED_CALL_BOUND.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        try {
            var config = spiedConfig(Map.of("MODEL_REQUEST_TIMEOUT_SECONDS", "1", "MAX_RETRIES", "0"));
            var endpoint = "http://%s:%d/v1/".formatted(server.getAddress().getHostString(), server.getAddress().getPort());
            when(config.models().openAi().endpoint()).thenReturn(endpoint);
            when(config.models().qwen().endpoint()).thenReturn(endpoint);
            when(config.models().anthropic().endpoint()).thenReturn(endpoint);
            when(config.models().anthropic().apiKey()).thenReturn("test-key");
            var model = subAgentModel(new ModelFactory(config, budgetManager, new GenAiMetrics(OpenTelemetry.noop(), "org.quaia")),
                    config, address);
            var start = System.nanoTime();

            assertThatThrownBy(() -> model.chatModel().chat("ping")).hasStackTraceContaining("timed out");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(UNANSWERED_CALL_BOUND);
        } finally {
            answer.countDown();
            server.stop(0);
        }
    }

    @Test
    void models_shouldTimeOutAModelCallAfterFiveMinutes_whenNoTimeoutIsConfigured() {
        assertThat(agentConfig.models().requestTimeout()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void models_shouldRejectTheRequestTimeout_whenItIsNotPositive() {
        assertThatThrownBy(() -> withEnvironment(Map.of("MODEL_REQUEST_TIMEOUT_SECONDS", "0")))
                .hasMessageContaining("MODEL_REQUEST_TIMEOUT_SECONDS");
    }

    private JsonNode anthropicRequestBodyOf(AgentConfig config) throws IOException {
        return anthropicRequestBodyOf(config, factory -> subAgentModel(factory, config, "anthropic:claude-haiku-5-5"));
    }

    private JsonNode anthropicRequestBodyOf(AgentConfig config, Function<ModelFactory, GenAiModel> modelOf) throws IOException {
        var receivedBody = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/messages", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
            var response = MINIMAL_ANTHROPIC_MESSAGE.getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var address = server.getAddress();
            when(config.models().anthropic().endpoint()).thenReturn("http://%s:%d/v1/".formatted(address.getHostString(),
                    address.getPort()));
            when(config.models().anthropic().apiKey()).thenReturn("test-key");
            var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

            assertThat(modelOf.apply(factory).chatModel().chat("ping")).isEqualTo("pong");
            return new ObjectMapper().readTree(receivedBody.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shouldGetHCompanyModel() {
        GenAiModel model = subAgentModel(modelFactory, agentConfig, "hcompany:holo3-1-35b-a3b");
        assertThat(model).isNotNull();
        assertThat(model.chatModel()).isNotNull();
    }

    @Test
    void shouldGetQwenModel() {
        GenAiModel model = subAgentModel(modelFactory, agentConfig, "qwen:Qwen/Qwen3.8-27B");
        assertThat(model).isNotNull();
        assertThat(model.chatModel()).isNotNull();
    }

    @Test
    void shouldGetSchemaConstrainedGroundingModelForEverySelfHostedProvider() {
        assertThat(modelFactory.getSchemaConstrainedGroundingModel("test_operation", "hcompany:holo3-1-35b-a3b")
                .chatModel()).isNotNull();
        assertThat(modelFactory.getSchemaConstrainedGroundingModel("test_operation", "qwen:Qwen/Qwen3.8-27B")
                .chatModel()).isNotNull();
    }

    /**
     * Pins that the shared H Company endpoint is asked with thinking on for a sub-agent, which otherwise never reaches the
     * final-result tool, and off for grounding, whose schema-constrained answer would otherwise arrive empty inside the think
     * block.
     */
    @Test
    void shouldAskHCompanyDifferentlyForAnAgentThanForGrounding() {
        var agentParameters = openAiParametersOf(
                subAgentModel(modelFactory, agentConfig, "hcompany:holo3-1-35b-a3b"));
        var groundingParameters = openAiParametersOf(
                modelFactory.getSchemaConstrainedGroundingModel("test_operation", "hcompany:holo3-1-35b-a3b"));

        assertThat(thinkingEnabledIn(agentParameters)).isEqualTo(agentConfig.models().hCompany().agentThinkingEnabled());
        assertThat(agentParameters.temperature()).isEqualTo(agentConfig.models().hCompany().agentTemperature());
        assertThat(thinkingEnabledIn(groundingParameters)).isFalse();
        assertThat(groundingParameters.temperature()).isEqualTo(agentConfig.models().temperature());
    }

    @Test
    void shouldGroundOnHCompanyAtTheConfiguredGlobalTemperature() {
        var config = spiedConfig();
        when(config.models().temperature()).thenReturn(0.3);
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var parameters = openAiParametersOf(
                factory.getSchemaConstrainedGroundingModel("test_operation", "hcompany:holo3-1-35b-a3b"));

        assertThat(parameters.temperature()).isEqualTo(0.3);
    }

    @Test
    void shouldAskQwenWithTheConfiguredAgentThinkingAtTheGlobalTemperature() {
        var config = spiedConfig(Map.of("QWEN_AGENT_THINKING_ENABLED", "false"));
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var defaultParameters = openAiParametersOf(
                subAgentModel(modelFactory, agentConfig, "qwen:Qwen/Qwen3.8-27B"));
        var configuredParameters = openAiParametersOf(
                subAgentModel(factory, config, "qwen:Qwen/Qwen3.8-27B"));

        assertThat(thinkingEnabledIn(defaultParameters)).isTrue();
        assertThat(thinkingEnabledIn(configuredParameters)).isFalse();
        assertThat(configuredParameters.temperature()).isEqualTo(config.models().temperature());
    }

    /** vLLM rejects a tool choice on a request without tools, which a schema-constrained grounding request always is. */
    @Test
    void shouldSendNoToolChoiceWhenQwenGrounds() {
        var agentParameters = openAiParametersOf(
                subAgentModel(modelFactory, agentConfig, "qwen:Qwen/Qwen3.8-27B"));
        var groundingParameters = openAiParametersOf(
                modelFactory.getSchemaConstrainedGroundingModel("test_operation", "qwen:Qwen/Qwen3.8-27B"));

        assertThat(agentParameters.toolChoice()).isEqualTo(REQUIRED);
        assertThat(groundingParameters.toolChoice()).isNull();
        assertThat(thinkingEnabledIn(groundingParameters)).isFalse();
    }

    /** vLLM's uvicorn drops the body of a request that offers an h2c upgrade, so a cleartext endpoint must never get that offer. */
    @Test
    void getModel_shouldSendBodyWithoutH2cUpgrade_whenSelfHostedEndpointIsCleartext() throws IOException {
        var request = selfHostedRequestOf(spiedConfig(),
                factory -> subAgentModel(factory, agentConfig, "qwen:Qwen/Qwen3.8-27B"));

        assertThat(request.offeredUpgrade()).isFalse();
        assertThat(request.body()).contains("Qwen/Qwen3.8-27B", "ping");
    }

    @Test
    void getModel_shouldAccountTheUsageUnderTheConfiguredModelAndTheModelIdSentToTheProvider() throws IOException {
        budgetManager.beginTask("task-1");

        selfHostedRequestOf(spiedConfig(),
                factory -> factory.getModel("test_operation", "qwen:Qwen/Qwen3.8-27B", new ModelSettings(NONE, 4096)));

        assertThat(budgetManager.releaseTask("task-1")).singleElement().satisfies(usage -> {
            assertThat(usage.configuredModel()).isEqualTo("qwen:Qwen/Qwen3.8-27B");
            assertThat(usage.requestModel()).isEqualTo("Qwen/Qwen3.8-27B");
            assertThat(usage.requests()).isEqualTo(1);
        });
    }

    /** Asks the Qwen model {@code modelOf} builds on a local endpoint configured with the key {@code test-key}. */
    private ReceivedRequest selfHostedRequestOf(AgentConfig config, Function<ModelFactory, GenAiModel> modelOf) throws IOException {
        var receivedRequest = new AtomicReference<ReceivedRequest>();
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
            var headers = exchange.getRequestHeaders();
            receivedRequest.set(new ReceivedRequest(headers.containsKey("Upgrade"), headers.getFirst("Authorization"), body));
            var response = MINIMAL_CHAT_COMPLETION.getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var address = server.getAddress();
            when(config.models().qwen().endpoint()).thenReturn("http://%s:%d/v1/".formatted(address.getHostString(), address.getPort()));
            when(config.models().qwen().apiKey()).thenReturn("test-key");
            var factory = new ModelFactory(config, budgetManager, new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

            assertThat(modelOf.apply(factory).chatModel().chat("ping")).isEqualTo("pong");
            return receivedRequest.get();
        } finally {
            server.stop(0);
        }
    }

    /** A spy of the real configuration whose model and prompt-guard settings are spies too, so that a test stubs any of them. */
    private static AgentConfig spiedConfig() {
        return spiedConfig(Map.of());
    }

    /** A spied configuration read with these environment variables, for the settings its records read from their own fields. */
    private static AgentConfig spiedConfig(Map<String, String> environment) {
        var config = spy(withEnvironment(environment));
        var models = spy(config.models());
        lenient().doReturn(models).when(config).models();
        lenient().doReturn(spy(models.google())).when(models).google();
        lenient().doReturn(spy(models.openAi())).when(models).openAi();
        lenient().doReturn(spy(models.groq())).when(models).groq();
        lenient().doReturn(spy(models.anthropic())).when(models).anthropic();
        lenient().doReturn(spy(models.hCompany())).when(models).hCompany();
        lenient().doReturn(spy(models.qwen())).when(models).qwen();
        lenient().doReturn(spy(config.promptGuard())).when(config).promptGuard();
        return config;
    }

    private static GenAiModel subAgentModel(ModelFactory factory, AgentConfig config, String address) {
        return factory.getModel("test_operation", address, config.models().subAgentSettings(address));
    }

    private record ReceivedRequest(boolean offeredUpgrade, String authorization, String body) {
    }

    private static OpenAiChatRequestParameters openAiParametersOf(GenAiModel model) {
        assertThat(model.chatModel().defaultRequestParameters()).isInstanceOf(OpenAiChatRequestParameters.class);
        return (OpenAiChatRequestParameters) model.chatModel().defaultRequestParameters();
    }

    @SuppressWarnings("unchecked")
    private static boolean thinkingEnabledIn(OpenAiChatRequestParameters parameters) {
        var chatTemplateKwargs = (Map<String, Object>) parameters.customParameters().get("chat_template_kwargs");
        return (boolean) chatTemplateKwargs.get("enable_thinking");
    }

    @Test
    void shouldRejectSchemaConstrainedGroundingForHostedProvider() {
        assertThatThrownBy(
                () -> modelFactory.getSchemaConstrainedGroundingModel("test_operation", "google-gla:gemini-pro"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'google-gla:gemini-pro'");
    }

    @Test
    void genAiModel_shouldCloseIfCloseable() throws Exception {
        ChatModel chatModel = mock(ChatModel.class, withSettings().extraInterfaces(AutoCloseable.class));
        GenAiModel genAiModel = new GenAiModel(chatModel);

        genAiModel.close();

        verify((AutoCloseable) chatModel).close();
    }

    @Test
    void genAiModel_shouldNotFailIfNonCloseable() {
        ChatModel chatModel = mock(ChatModel.class);
        GenAiModel genAiModel = new GenAiModel(chatModel);

        genAiModel.close();
        // Should not throw anything
    }

    @Test
    void getModel_shouldAskClaudeOnTheAnthropicApiAdaptivelyWithTheAgentCap_whenNameHasAnthropicPrefix() throws IOException {
        var body = anthropicRequestBodyOf(spiedConfig(),
                factory -> factory.getModel("test_operation", "anthropic:claude-haiku-5-5", new ModelSettings(MEDIUM, 4096)));

        assertThat(body.at("/model").asText()).isEqualTo("claude-haiku-5-5");
        assertThat(body.at("/max_tokens").asInt()).isEqualTo(4096);
        assertThat(body.at("/thinking/type").asText()).isEqualTo("adaptive");
        assertThat(body.at("/output_config/effort").asText()).isEqualTo("medium");
        assertThat(body.has("tool_choice")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude-sonnet-4-5", "claude-opus-6", "claude-3-opus", "claude-opus-5-thinking", "claude-opus-50"})
    void getModel_shouldRejectAnAnthropicModelThatIsNotClaude5(String modelName) {
        var settings = new ModelSettings(NONE, 2048);

        assertThatThrownBy(() -> modelFactory.getModel("test_operation", "anthropic:" + modelName, settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Unsupported Claude model '%s': only Claude 5 models".formatted(modelName));
    }

    @ParameterizedTest
    @CsvSource({"MINIMAL, low", "LOW, low", "MEDIUM, medium", "HIGH, high", "XHIGH, xhigh"})
    void getModel_shouldAskClaudeAtTheEffortOfTheAgent(ThinkingEffort effort, String expectedEffort) throws IOException {
        var body = anthropicRequestBodyOf(spiedConfig(),
                factory -> factory.getModel("test_operation", "anthropic:claude-opus-5", new ModelSettings(effort, 2048)));

        assertThat(body.at("/thinking/type").asText()).isEqualTo("adaptive");
        assertThat(body.at("/output_config/effort").asText()).isEqualTo(expectedEffort);
        assertHasNoSamplingOrThinkingBudget(body);
    }

    private static void assertHasNoSamplingOrThinkingBudget(JsonNode claudeRequestBody) {
        assertThat(claudeRequestBody.has("temperature")).isFalse();
        assertThat(claudeRequestBody.has("top_p")).isFalse();
        assertThat(claudeRequestBody.has("top_k")).isFalse();
        assertThat(claudeRequestBody.at("/thinking").has("budget_tokens")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"anthropic:claude-opus-5", "anthropic:claude-sonnet-5", "anthropic:claude-haiku-5-5",
            "anthropic:claude-opus-5-20260101", "anthropic:claude-sonnet-5-4"})
    void getModel_shouldDisableThinkingAndForceATool_whenClaudeAcceptsDisabledThinking(String modelName) throws IOException {
        var body = anthropicRequestBodyOf(spiedConfig(),
                factory -> factory.getModel("test_operation", modelName, new ModelSettings(NONE, 2048)));

        assertThat(body.at("/thinking/type").asText()).isEqualTo("disabled");
        assertThat(body.at("/tool_choice/type").asText()).isEqualTo("any");
        assertThat(body.has("output_config")).isFalse();
        assertHasNoSamplingOrThinkingBudget(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"anthropic:claude-fable-5", "anthropic:claude-fable-5-2", "anthropic:claude-mythos-5",
            "anthropic:claude-opus-5-5",
            "anthropic:claude-sonnet-5-5", "anthropic:claude-opus-5-7", "anthropic:claude-opus-5-5-20261001"})
    void getModel_shouldThinkAdaptivelyAtLowEffort_whenClaudeRejectsDisabledThinking(String modelName) throws IOException {
        var body = anthropicRequestBodyOf(spiedConfig(),
                factory -> factory.getModel("test_operation", modelName, new ModelSettings(NONE, 2048)));

        assertThat(body.at("/thinking/type").asText()).isEqualTo("adaptive");
        assertThat(body.at("/output_config/effort").asText()).isEqualTo("low");
        assertThat(body.has("tool_choice")).isFalse();
    }

    @Test
    void getModel_shouldLogTheThinkingFallbackOncePerModel() {
        var settings = new ModelSettings(NONE, 2048);

        var messages = loggedMessagesOf(ModelFactory.class, () -> {
            modelFactory.getModel("test_operation", "anthropic:claude-fable-5", settings);
            modelFactory.getModel("test_operation", "anthropic:claude-fable-5", settings);
            modelFactory.getModel("test_operation", "anthropic:claude-mythos-5", settings);
        });

        assertThat(messages.stream().filter(message -> message.contains("rejects disabled thinking")))
                .containsExactly(
                        "Model 'claude-fable-5' rejects disabled thinking; falling back to adaptive thinking at effort 'low'.",
                        "Model 'claude-mythos-5' rejects disabled thinking; falling back to adaptive thinking at effort 'low'.");
    }

    @Test
    void getModel_shouldCallTheConfiguredQwenEndpointWithItsKeyAndTheAgentSettings() throws IOException {
        var config = spiedConfig();
        when(config.models().qwen().thinkingPresencePenalty()).thenReturn(0.5);

        var request = selfHostedRequestOf(config,
                factory -> factory.getModel("test_operation", "qwen:Qwen/Qwen3.8-27B", new ModelSettings(MEDIUM, 4096)));

        assertThat(request.authorization()).isEqualTo("Bearer test-key");
        var body = new ObjectMapper().readTree(request.body());
        assertThat(body.at("/model").asText()).isEqualTo("Qwen/Qwen3.8-27B");
        assertThat(body.at("/temperature").asDouble()).isEqualTo(1.0);
        assertThat(body.at("/top_p").asDouble()).isEqualTo(0.95);
        assertThat(body.at("/presence_penalty").asDouble()).isEqualTo(0.5);
        assertThat(body.at("/max_completion_tokens").asInt()).isEqualTo(4096);
        assertThat(body.at("/reasoning_effort").asText()).isEqualTo("medium");
        assertThat(body.at("/chat_template_kwargs/enable_thinking").asBoolean()).isTrue();
    }

    @Test
    void getModel_shouldBuildGeminiWithTheAgentCapAndNoSampling_whenNameHasGeminiApiPrefix() {
        var model = modelFactory.getModel("test_operation", "google-gla:gemini-3.8-flash", new ModelSettings(MEDIUM, 4096))
                .chatModel();

        assertThat(model.provider()).isEqualTo(GOOGLE_AI_GEMINI);
        assertThat(model.defaultRequestParameters().modelName()).isEqualTo("gemini-3.8-flash");
        assertThat(model.defaultRequestParameters().maxOutputTokens()).isEqualTo(4096);
        assertThat(model.defaultRequestParameters().temperature()).isNull();
        assertThat(model.defaultRequestParameters().topP()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"NONE, MINIMAL", "MINIMAL, MINIMAL", "LOW, LOW", "MEDIUM, MEDIUM", "HIGH, HIGH", "XHIGH, HIGH"})
    void geminiThinkingLevel_shouldMapTheEffortOntoTheLevelsGeminiHas(ThinkingEffort effort, GeminiThinkingLevel expectedLevel) {
        assertThat(ModelFactory.geminiThinkingLevel(effort)).isEqualTo(expectedLevel);
    }

    @ParameterizedTest
    @CsvSource({"MINIMAL, low", "LOW, low", "MEDIUM, medium", "HIGH, xhigh", "XHIGH, xhigh"})
    void getModel_shouldAskQwenWithItsThinkingSamplingAndAReasoningEffortItAccepts(ThinkingEffort effort,
                                                                                               String expectedReasoningEffort) {
        var config = spiedConfig();
        when(config.models().qwen().thinkingPresencePenalty()).thenReturn(1.2);
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var settings = new ModelSettings(effort, 4096);

        var parameters = openAiParametersOf(factory.getModel("test_operation", "qwen:Qwen/Qwen3.8-27B-FP8", settings));

        assertThat(parameters.modelName()).isEqualTo("Qwen/Qwen3.8-27B-FP8");
        assertThat(parameters.temperature()).isEqualTo(1.0);
        assertThat(parameters.topP()).isEqualTo(0.95);
        assertThat(parameters.presencePenalty()).isEqualTo(1.2);
        assertThat(parameters.maxCompletionTokens()).isEqualTo(4096);
        assertThat(parameters.reasoningEffort()).isEqualTo(expectedReasoningEffort);
        assertThat(thinkingEnabledIn(parameters)).isTrue();
        assertThat(parameters.toolChoice()).isEqualTo(REQUIRED);
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0, 1.5})
    void getModel_shouldSwitchQwenThinkingOffWithItsNonThinkingSampling_whenNoEffortIsSet(double presencePenalty) {
        var config = spiedConfig();
        when(config.models().qwen().nonThinkingPresencePenalty()).thenReturn(presencePenalty);
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var parameters = openAiParametersOf(
                factory.getModel("test_operation", "qwen:Qwen/Qwen3.8-27B-FP8", new ModelSettings(NONE, 4096)));

        assertThat(parameters.temperature()).isEqualTo(0.7);
        assertThat(parameters.topP()).isEqualTo(0.8);
        assertThat(parameters.presencePenalty()).isEqualTo(presencePenalty);
        assertThat(parameters.maxCompletionTokens()).isEqualTo(4096);
        assertThat(parameters.reasoningEffort()).isNull();
        assertThat(thinkingEnabledIn(parameters)).isFalse();
        assertThat(parameters.toolChoice()).isEqualTo(REQUIRED);
    }

    @Test
    void getModel_shouldRejectAQwenName_whenNoQwenEndpointIsSet() {
        var config = spiedConfig();
        when(config.models().qwen().endpoint()).thenReturn("");
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        assertThatThrownBy(() -> factory.getModel("test_operation", "qwen:Qwen/Qwen3.8-27B-FP8", new ModelSettings(NONE, 4096)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("QWEN_ENDPOINT must be set to use the model 'qwen:Qwen/Qwen3.8-27B-FP8'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"gpt-5.4", "claude-opus-5-5", "gemini-3.8-flash", "mistral:mistral-large", "Anthropic:claude-opus-5"})
    void getModel_shouldRejectANameWithoutASupportedProviderPrefix(String modelName) {
        assertThatThrownBy(() -> modelFactory.getModel("test_operation", modelName, new ModelSettings(NONE, 4096)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(("Unsupported model address '%s': expected the provider prefix 'anthropic:', 'google-gla:', 'google-vertex:', "
                        + "'openai:', 'groq:', 'qwen:', 'hcompany:'").formatted(modelName));
    }

    @ParameterizedTest
    @CsvSource(value = {"NONE, null", "MINIMAL, minimal", "LOW, low", "MEDIUM, medium", "HIGH, high", "XHIGH, xhigh"}, nullValues = "null")
    void getModel_shouldAskOpenAiAtTheReasoningEffortOfTheAgentWithItsCapAndNoSampling(ThinkingEffort effort,
                                                                                                   String expectedReasoningEffort) {
        var parameters = openAiParametersOf(
                modelFactory.getModel("test_operation", "openai:gpt-5.4", new ModelSettings(effort, 4096)));

        assertThat(parameters.modelName()).isEqualTo("gpt-5.4");
        assertThat(parameters.reasoningEffort()).isEqualTo(expectedReasoningEffort);
        assertThat(parameters.maxCompletionTokens()).isEqualTo(4096);
        assertThat(parameters.temperature()).isNull();
        assertThat(parameters.topP()).isNull();
        assertThat(parameters.toolChoice()).isEqualTo(REQUIRED);
    }

    @ParameterizedTest
    @CsvSource(value = {"NONE, null", "MINIMAL, low", "LOW, low", "MEDIUM, medium", "HIGH, high", "XHIGH, high"}, nullValues = "null")
    void getModel_shouldAskGroqAtAReasoningEffortItAcceptsWithItsCapAndNoSampling(ThinkingEffort effort,
                                                                                              String expectedReasoningEffort) {
        var parameters = openAiParametersOf(
                modelFactory.getModel("test_operation", "groq:openai/gpt-oss-120b", new ModelSettings(effort, 4096)));

        assertThat(parameters.modelName()).isEqualTo("openai/gpt-oss-120b");
        assertThat(parameters.reasoningEffort()).isEqualTo(expectedReasoningEffort);
        assertThat(parameters.maxCompletionTokens()).isEqualTo(4096);
        assertThat(parameters.temperature()).isNull();
        assertThat(parameters.topP()).isNull();
        assertThat(parameters.toolChoice()).isEqualTo(REQUIRED);
    }

    @Test
    void getModel_shouldBuildGeminiOnVertexAi_whenNameHasVertexPrefix() {
        var model = modelFactory.getModel("test_operation", "google-vertex:gemini-3.8-flash", new ModelSettings(NONE, 4096))
                .chatModel();

        assertThat(model.provider()).isEqualTo(GOOGLE_VERTEX_AI_GEMINI);
    }

    @Test
    void getModel_shouldWarnThatGeminiOnVertexAiIgnoresTheThinkingEffort() {
        var messages = loggedMessagesOf(ModelFactory.class,
                () -> modelFactory.getModel("test_operation", "google-vertex:gemini-3.8-flash", new ModelSettings(HIGH, 4096)));

        assertThat(messages).contains("Gemini on Vertex AI takes no thinking effort; model 'gemini-3.8-flash' ignores the effort 'HIGH'.");
    }

    @Test
    void getModel_shouldBuildGeminiOnVertexAi_whenTheGoogleApiProviderIsVertexAi() {
        var config = spiedConfig(Map.of("GOOGLE_API_PROVIDER", "vertex_ai"));
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var address = config.models().addressOf("model.name", "google", "gemini-3.8-flash");

        var model = subAgentModel(factory, config, address).chatModel();

        assertThat(model.provider()).isEqualTo(GOOGLE_VERTEX_AI_GEMINI);
    }

    @Test
    void getModel_shouldRejectClaude_whenNoAnthropicApiKeyIsSet() {
        var config = spiedConfig();
        when(config.models().anthropic().apiKey()).thenReturn(" ");
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var settings = new ModelSettings(NONE, 2048);

        assertThatThrownBy(() -> factory.getModel("test_operation", "anthropic:claude-haiku-5-5", settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Anthropic API Key is missing for ANTHROPIC_API provider");
    }

    @ParameterizedTest
    @CsvSource({"google-gla:gemini-3.8-flash, GOOGLE_API_KEY, gemini-3.8-flash",
            "google-vertex:gemini-3.8-flash, GOOGLE_PROJECT, gemini-3.8-flash",
            "google-vertex:gemini-3.8-flash, GOOGLE_LOCATION, gemini-3.8-flash",
            "groq:openai/gpt-oss-120b, GROQ_API_KEY, openai/gpt-oss-120b",
            "groq:openai/gpt-oss-120b, GROQ_ENDPOINT, openai/gpt-oss-120b"})
    void getModel_shouldNameTheUnsetVariableAndTheModel_whenTheProviderOfTheModelNeedsIt(String modelName,
                                                                                                    String unsetVariable,
                                                                                                    String expectedModel) {
        var factory = factoryWithout(unsetVariable, spiedConfig());
        var settings = new ModelSettings(NONE, 2048);

        assertThatThrownBy(() -> factory.getModel("test_operation", modelName, settings))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("%s is not set, but the model '%s' needs it".formatted(unsetVariable, expectedModel));
    }

    @Test
    void getModel_shouldNameTheUnsetGoogleProject_whenClaudeRunsOnVertexAi() {
        var config = spiedConfig();
        when(config.models().anthropic().provider()).thenReturn(ModelProviderSettings.AnthropicApiProvider.VERTEX_AI);
        var factory = factoryWithout("GOOGLE_PROJECT", config);

        assertThatThrownBy(() -> subAgentModel(factory, config, "anthropic:claude-haiku-5-5"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("GOOGLE_PROJECT is not set, but the model 'claude-haiku-5-5' needs it");
    }

    @Test
    void getModel_shouldBuildClaude_whenNoGoogleOrGroqSettingIsSet() {
        var config = spiedConfig();
        when(config.models().anthropic().apiKey()).thenReturn("test-key");
        when(config.models().google().apiToken()).thenReturn("");
        when(config.models().google().project()).thenReturn("");
        when(config.models().google().location()).thenReturn("");
        when(config.models().groq().apiKey()).thenReturn("");
        when(config.models().groq().endpoint()).thenReturn("");
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        assertThat(factory.getModel("test_operation", "anthropic:claude-haiku-5-5", new ModelSettings(NONE,
                2048)).chatModel().provider())
                .isEqualTo(ANTHROPIC);
    }

    private static ModelFactory factoryWithout(String unsetVariable, AgentConfig config) {
        switch (unsetVariable) {
            case "GOOGLE_API_KEY" -> when(config.models().google().apiToken()).thenReturn("");
            case "GOOGLE_PROJECT" -> when(config.models().google().project()).thenReturn("");
            case "GOOGLE_LOCATION" -> when(config.models().google().location()).thenReturn("");
            case "GROQ_API_KEY" -> when(config.models().groq().apiKey()).thenReturn("");
            case "GROQ_ENDPOINT" -> when(config.models().groq().endpoint()).thenReturn("");
            default -> throw new IllegalArgumentException("Unknown variable %s".formatted(unsetVariable));
        }
        return new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"anthropic:", "google-gla:", "google-vertex:", "openai:", "groq:", "qwen: "})
    void getModel_shouldRejectAProviderPrefixWithoutAModel(String modelName) {
        assertThatThrownBy(() -> modelFactory.getModel("test_operation", modelName, new ModelSettings(NONE, 4096)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("names no model");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void modelSettings_shouldRejectANonPositiveOutputCap(int maxOutputTokens) {
        assertThatThrownBy(() -> new ModelSettings(MEDIUM, maxOutputTokens))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(String.valueOf(maxOutputTokens));
    }

    @Test
    void shouldScreenNoModel_whenThePromptInjectionCheckIsDisabled() {
        var models = List.of(
                subAgentModel(modelFactory, agentConfig, "google-gla:gemini-pro"),
                modelFactory.getModel("test_operation", "anthropic:claude-haiku-5-5", new ModelSettings(MEDIUM, 4096)),
                modelFactory.getSchemaConstrainedGroundingModel("test_operation", "qwen:Qwen/Qwen3.8-27B"));

        assertThat(models).extracting(GenAiModel::chatModel).noneMatch(GuardedChatModel.class::isInstance);
    }

    @ParameterizedTest
    @ValueSource(strings = {"qwen:Qwen/Qwen3.8-27B", "hcompany:holo3-1-35b-a3b"})
    void getModel_shouldGiveTheModelThePagesOfAPdfAsImages_whenItsProviderCannotReadAPdf(String address) {
        assertThat(subAgentModel(modelFactory, agentConfig, address).chatModel()).isInstanceOf(PdfPageImagesChatModel.class);
        assertThat(modelFactory.getSchemaConstrainedGroundingModel("test_operation", address).chatModel())
                .isInstanceOf(PdfPageImagesChatModel.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"google-gla:gemini-pro", "openai:gpt-5.4", "groq:mixtral-8x7b", "anthropic:claude-haiku-5-5"})
    void getModel_shouldGiveTheModelAPdfAsItIs_whenItsProviderReadsAPdf(String address) {
        assertThat(subAgentModel(modelFactory, agentConfig, address).chatModel()).isInstanceOf(BoundedChatModel.class);
    }

    @Test
    void shouldScreenEveryModel_whenThePromptInjectionCheckIsEnabled() {
        var config = spiedConfig();
        when(config.promptGuard().checkEnabled()).thenReturn(true);
        when(config.promptGuard().serviceUrl()).thenReturn(Optional.of("http://localhost:8080"));
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));

        var models = List.of(
                subAgentModel(factory, config, "google-gla:gemini-pro"),
                subAgentModel(factory, config, "qwen:Qwen/Qwen3.8-27B"),
                factory.getModel("test_operation", "anthropic:claude-haiku-5-5", new ModelSettings(MEDIUM, 4096)),
                factory.getSchemaConstrainedGroundingModel("test_operation", "qwen:Qwen/Qwen3.8-27B"));

        assertThat(models).extracting(GenAiModel::chatModel).allMatch(GuardedChatModel.class::isInstance);
    }

    @ParameterizedTest
    @CsvSource({
            "OPENAI_API, MEDIUM, HIGH", "OPENAI_API, ULTRA_HIGH, HIGH", "OPENAI_API, LOW, LOW", "OPENAI_API, AUTO, AUTO",
            "GROQ_API, MEDIUM, HIGH", "GEMINI_API, MEDIUM, MEDIUM", "GEMINI_API, ULTRA_HIGH, ULTRA_HIGH", "CLAUDE, MEDIUM, MEDIUM"})
    void acceptedDetailLevel_shouldBeALevelTheRoutesClientSends_whenALevelIsRequested(ModelFactory.ProviderRoute route,
                                                                                      ImageContent.DetailLevel requested,
                                                                                      ImageContent.DetailLevel expected) {
        assertThat(route.acceptedDetailLevel(requested)).isEqualTo(expected);
    }
}
