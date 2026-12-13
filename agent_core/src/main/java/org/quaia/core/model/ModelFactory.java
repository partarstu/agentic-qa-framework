// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.data.message.ImageContent.DetailLevel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.googleai.GeminiMode;
import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GeminiThinkingConfig.GeminiThinkingLevel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.vertexai.gemini.VertexAiGeminiChatModel;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.vertexai.anthropic.VertexAiAnthropicChatModel;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.ModelProviderSettings.AnthropicApiProvider;
import org.quaia.core.config.ModelProviderSettings.AnthropicEffort;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.PdfPageImagesChatModel.PageImageSource;
import org.quaia.core.telemetry.GenAiMetrics;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.langchain4j.model.chat.request.ToolChoice.REQUIRED;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpClientBuilderFor;
import static org.quaia.core.telemetry.GenAiAttributes.providerName;
import static org.quaia.core.utils.CommonUtils.isBlank;

/**
 * Creates the model of every agent from its address, a provider prefix and the model's name, and from its settings; each model is
 * kept within its task's limits and its context window and screened by the prompt guard when that is on.
 */
@Singleton
public class ModelFactory {
    private static final String CHAT_TEMPLATE_KWARGS = "chat_template_kwargs";
    private static final String ENABLE_THINKING = "enable_thinking";
    private static final String OUTPUT_CONFIG = "output_config";
    private static final String EFFORT = "effort";
    private static final Logger LOG = LoggerFactory.getLogger(ModelFactory.class);
    // The OpenAI client needs a key; the signing HTTP client replaces it with the identity token on every request.
    private static final String IDENTITY_TOKEN_SIGNED = "identity-token-signed";
    private static final String FAMILY = "family";
    private static final String MINOR_VERSION = "minor";
    // The family, major version 5, an optional minor version and an optional snapshot date; the minor version has at most two
    // digits, so the date of claude-opus-5-20260101 is not read as one.
    private static final Pattern CLAUDE_5_MODEL = Pattern.compile("claude-(?<family>[a-z]+)-5(?:-(?<minor>\\d{1,2}))?(?:-\\d{8})?");
    private static final int DISABLED_THINKING_UNSUPPORTED_SINCE_MINOR = 5;
    private static final double QWEN_THINKING_TEMPERATURE = 1.0;
    private static final double QWEN_THINKING_TOP_P = 0.95;
    private static final double QWEN_NON_THINKING_TEMPERATURE = 0.7;
    private static final double QWEN_NON_THINKING_TOP_P = 0.8;

    private final AgentConfig agentConfig;
    private final BudgetManager budgetManager;
    private final GenAiMetrics genAiMetrics;
    private final @Nullable PromptGuard promptGuard;
    private final ContextWindows contextWindows;
    private final PageImageSource pdfPageImages;
    private final Set<String> loggedThinkingFallbacks = ConcurrentHashMap.newKeySet();

    @Inject
    public ModelFactory(AgentConfig agentConfig, BudgetManager budgetManager, GenAiMetrics genAiMetrics) {
        this.agentConfig = agentConfig;
        this.budgetManager = budgetManager;
        this.genAiMetrics = genAiMetrics;
        this.promptGuard = agentConfig.promptGuard().checkEnabled() ? PromptGuard.from(agentConfig) : null;
        this.contextWindows = new ContextWindows(agentConfig.models());
        this.pdfPageImages = new PageImageSource(new DocumentConversionClient(agentConfig));
    }

    /**
     * Creates the model serving the given operation (e.g. {@code execute_test_step}), under which every token and call duration of the
     * model is accounted, from its address and its settings; a sampling setting left out is the provider's own default.
     *
     * @throws IllegalArgumentException if the address has no supported provider, names a Claude model that is not Claude 5, or names a
     *                                  self-hosted model while its endpoint is not set
     */
    public GenAiModel getModel(@NotNull String operationName, @NotNull String address, @NotNull ModelSettings settings) {
        var model = ModelAddress.parse(address);
        var modelName = model.modelName();
        var viaVertexAi = isViaVertexAi(model.route());
        var maxRetries = requireNonNullElse(settings.maxRetries(), agentConfig.getMaxRetries());
        var listener = buildListener(operationName, modelName, address, model.route(), viaVertexAi);
        var chatModel = switch (model.route()) {
            case CLAUDE -> viaVertexAi ? vertexAiAnthropicModel(modelName, listener, settings)
                    : anthropicApiModel(modelName, maxRetries, listener, settings.maxOutputTokens(),
                    claudeAdaptiveEffort(modelName, settings.thinkingEffort()));
            case GEMINI_API -> geminiApiModelBuilder(modelName, maxRetries, listener)
                    .maxOutputTokens(settings.maxOutputTokens())
                    .temperature(settings.temperature())
                    .topP(settings.topP())
                    .thinkingConfig(geminiThinkingConfig(geminiThinkingLevel(settings.thinkingEffort())))
                    .build();
            case GEMINI_VERTEX_AI -> vertexAiGeminiModel(modelName, maxRetries, listener, settings);
            case OPENAI_API -> openAiModelBuilder(modelName, maxRetries, listener)
                    .maxCompletionTokens(settings.maxOutputTokens())
                    .temperature(settings.temperature())
                    .topP(settings.topP())
                    .reasoningEffort(openAiReasoningEffort(settings.thinkingEffort()))
                    .build();
            case GROQ_API -> groqModelBuilder(modelName, maxRetries, listener)
                    .maxCompletionTokens(settings.maxOutputTokens())
                    .temperature(settings.temperature())
                    .topP(settings.topP())
                    .reasoningEffort(groqReasoningEffort(settings.thinkingEffort()))
                    .build();
            case QWEN_ENDPOINT -> qwenModel(address, modelName, maxRetries, listener, settings);
            case HCOMPANY_ENDPOINT -> hCompanyAgentModel(address, modelName, maxRetries, listener, settings);
        };
        return bounded(model.route(), viaVertexAi, modelName, chatModel);
    }

    /**
     * A GUI grounding model which answers under a JSON schema instead of through a tool call, and therefore needs neither
     * thinking nor the sampling headroom the agentic sub-agents run with.
     *
     * @throws IllegalArgumentException if the address names no self-hosted grounding model
     */
    public GenAiModel getSchemaConstrainedGroundingModel(@NotNull String operationName, @NotNull String address) {
        var model = ModelAddress.parse(address);
        var modelName = model.modelName();
        var maxRetries = agentConfig.getMaxRetries();
        var listener = buildListener(operationName, modelName, address, model.route(), false);
        var models = agentConfig.models();
        var chatModel = switch (model.route()) {
            // The localization of H Company's model is documented and benchmarked with thinking off, because a schema-constrained
            // answer emitted inside an open think block arrives as reasoning with the content empty.
            case HCOMPANY_ENDPOINT -> selfHostedModel(modelName, maxRetries, listener, models.hCompany().endpoint(),
                    models.hCompany().apiKey(), null, false, models.temperature(), models.maxOutputTokens());
            // No tool choice, because vLLM rejects one on a schema-constrained request, which carries no tools.
            case QWEN_ENDPOINT -> selfHostedModel(modelName, maxRetries, listener, models.qwen().endpoint(), models.qwen().apiKey(),
                    null, false, models.temperature(), models.maxOutputTokens());
            default -> throw new IllegalArgumentException(
                    "Schema-constrained grounding is only served by a self-hosted model, not by '%s'".formatted(address));
        };
        return bounded(model.route(), false, modelName, chatModel);
    }

    /**
     * The model kept within its task's run limits and its context window, given the pages of a PDF as images when its provider cannot
     * read a PDF, and screened by the prompt guard when that is on.
     */
    private GenAiModel bounded(ProviderRoute route, boolean viaVertexAi, String modelName, ChatModel chatModel) {
        ChatModel boundedModel = new BoundedChatModel(chatModel, budgetManager, contextWindows.of(route, viaVertexAi, modelName));
        var readableModel = route.isPdfInputSupported() ? boundedModel : new PdfPageImagesChatModel(boundedModel, pdfPageImages);
        return new GenAiModel(promptGuard == null ? readableModel : new GuardedChatModel(readableModel, promptGuard));
    }

    /**
     * One listener per model: it carries the operation, the provider and the endpoint of that model, so that the usage it records needs
     * nothing from the call site to be attributed.
     */
    private ChatModelEventListener buildListener(String operationName, String modelName, String address, ProviderRoute route,
                                                 boolean viaVertexAi) {
        return new ChatModelEventListener(budgetManager, genAiMetrics, operationName, providerName(route, viaVertexAi), modelName, address,
                serverAddress(route, viaVertexAi));
    }

    // Claude is reached through Vertex AI when the Anthropic provider says so; Gemini names its route in its prefix.
    private boolean isViaVertexAi(ProviderRoute route) {
        return switch (route) {
            case CLAUDE -> agentConfig.models().anthropic().provider() == AnthropicApiProvider.VERTEX_AI;
            case GEMINI_VERTEX_AI -> true;
            case GEMINI_API, OPENAI_API, GROQ_API, QWEN_ENDPOINT, HCOMPANY_ENDPOINT -> false;
        };
    }

    /** The request host reported as {@code server.address}, or {@code null} for a provider addressed through its vendor SDK. */
    private @Nullable String serverAddress(ProviderRoute route, boolean viaVertexAi) {
        return switch (route) {
            case OPENAI_API -> hostOf(agentConfig.models().openAi().endpoint());
            case GROQ_API -> hostOf(agentConfig.models().groq().endpoint());
            case HCOMPANY_ENDPOINT -> hostOf(agentConfig.models().hCompany().endpoint());
            case QWEN_ENDPOINT -> hostOf(agentConfig.models().qwen().endpoint());
            case CLAUDE -> viaVertexAi ? null : hostOf(agentConfig.models().anthropic().endpoint());
            case GEMINI_API, GEMINI_VERTEX_AI -> null;
        };
    }

    private static @Nullable String hostOf(@Nullable String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return null;
        }
        try {
            return URI.create(endpoint.trim()).getHost();
        } catch (IllegalArgumentException e) {
            LOG.debug("A model endpoint is not a valid URI, reporting no server address for it.");
            return null;
        }
    }

    private VertexAiGeminiChatModel.VertexAiGeminiChatModelBuilder vertexAiGeminiModelBuilder(String modelName, int maxRetries,
                                                                                              ChatModelEventListener listener) {
        return VertexAiGeminiChatModel.builder()
                .project(requiredSetting(agentConfig.models().google().project(), "GOOGLE_PROJECT", modelName))
                .location(requiredSetting(agentConfig.models().google().location(), "GOOGLE_LOCATION", modelName))
                .modelName(modelName)
                .maxRetries(maxRetries)
                .logResponses(agentConfig.models().modelLoggingEnabled())
                .listeners(List.of(listener));
    }

    /** The Vertex AI Gemini client takes no thinking configuration, so the model thinks at its own default whatever the effort. */
    private ChatModel vertexAiGeminiModel(String modelName, int maxRetries, ChatModelEventListener listener, ModelSettings settings) {
        if (settings.thinkingEffort() != ThinkingEffort.NONE) {
            LOG.warn("Gemini on Vertex AI takes no thinking effort; model '{}' ignores the effort '{}'.", modelName,
                    settings.thinkingEffort());
        }
        var builder = vertexAiGeminiModelBuilder(modelName, maxRetries, listener).maxOutputTokens(settings.maxOutputTokens());
        if (settings.temperature() != null) {
            builder.temperature(settings.temperature().floatValue());
        }
        if (settings.topP() != null) {
            builder.topP(settings.topP().floatValue());
        }
        return builder.build();
    }

    /** Claude on Vertex AI, which takes neither a thinking effort nor a temperature. */
    private ChatModel vertexAiAnthropicModel(String modelName, ChatModelEventListener listener, ModelSettings settings) {
        return VertexAiAnthropicChatModel.builder()
                .project(requiredSetting(agentConfig.models().google().project(), "GOOGLE_PROJECT", modelName))
                .location(requiredSetting(agentConfig.models().google().location(), "GOOGLE_LOCATION", modelName))
                .modelName(modelName)
                .maxTokens(settings.maxOutputTokens())
                .topP(settings.topP())
                .logResponses(agentConfig.models().modelLoggingEnabled())
                .listeners(List.of(listener))
                .build();
    }

    /** A model of the Gemini API, which must call a tool on every turn. */
    private GoogleAiGeminiChatModel.GoogleAiGeminiChatModelBuilder geminiApiModelBuilder(String modelName, int maxRetries,
                                                                                         ChatModelEventListener listener) {
        return GoogleAiGeminiChatModel.builder()
                .apiKey(requiredSetting(agentConfig.models().google().apiToken(), "GOOGLE_API_KEY", modelName))
                .modelName(modelName)
                .maxRetries(maxRetries)
                .timeout(agentConfig.models().requestTimeout())
                .toolConfig(GeminiMode.ANY)
                .logRequestsAndResponses(agentConfig.models().modelLoggingEnabled())
                .returnThinking(true)
                .sendThinking(true)
                .mediaResolutionPerPartEnabled(true)
                .listeners(List.of(listener));
    }

    private GeminiThinkingConfig geminiThinkingConfig(GeminiThinkingLevel thinkingLevel) {
        return GeminiThinkingConfig.builder()
                .includeThoughts(agentConfig.models().thinkingOutputEnabled())
                .thinkingLevel(thinkingLevel)
                .build();
    }

    /** Gemini cannot switch thinking off, so no effort asks for its lowest level, and it has nothing above {@code HIGH}. */
    static GeminiThinkingLevel geminiThinkingLevel(ThinkingEffort effort) {
        return switch (effort) {
            case NONE, MINIMAL -> GeminiThinkingLevel.MINIMAL;
            case LOW -> GeminiThinkingLevel.LOW;
            case MEDIUM -> GeminiThinkingLevel.MEDIUM;
            case HIGH, XHIGH -> GeminiThinkingLevel.HIGH;
        };
    }

    private OpenAiChatModel.OpenAiChatModelBuilder openAiModelBuilder(String modelName, int maxRetries, ChatModelEventListener listener) {
        return toolCallingOpenAiCompatibleModelBuilder(agentConfig.models().openAi().endpoint(), agentConfig.models().openAi().apiKey(),
                modelName, maxRetries, agentConfig.models().requestTimeout(), listener);
    }

    private OpenAiChatModel.OpenAiChatModelBuilder groqModelBuilder(String modelName, int maxRetries, ChatModelEventListener listener) {
        return toolCallingOpenAiCompatibleModelBuilder(requiredSetting(agentConfig.models().groq().endpoint(), "GROQ_ENDPOINT", modelName),
                requiredSetting(agentConfig.models().groq().apiKey(), "GROQ_API_KEY", modelName), modelName, maxRetries,
                agentConfig.models().requestTimeout(), listener);
    }

    /** Returns a setting that the provider of the model needs, failing with the name of its variable when it is not set. */
    private static String requiredSetting(@Nullable String value, String environmentVariable, String modelName) {
        if (isBlank(value)) {
            throw new IllegalStateException("%s is not set, but the model '%s' needs it".formatted(environmentVariable, modelName));
        }
        return value;
    }

    private static OpenAiChatModel.OpenAiChatModelBuilder toolCallingOpenAiCompatibleModelBuilder(String endpoint, String apiKey,
                                                                                                  String modelName, int maxRetries,
                                                                                                  Duration timeout,
                                                                                                  ChatModelEventListener listener) {
        return OpenAiChatModel.builder()
                .baseUrl(endpoint)
                .httpClientBuilder(httpClientBuilderFor(endpoint))
                .modelName(modelName)
                .maxRetries(maxRetries)
                .timeout(timeout)
                .apiKey(apiKey)
                .defaultRequestParameters(ChatRequestParameters.builder().toolChoice(REQUIRED).build())
                .listeners(List.of(listener));
    }

    /**
     * OpenAI's reasoning effort of the same name; without an effort none is sent, so that a model without reasoning, which rejects
     * the parameter, still runs.
     */
    private static @Nullable String openAiReasoningEffort(ThinkingEffort effort) {
        return effort == ThinkingEffort.NONE ? null : effort.name().toLowerCase(Locale.ROOT);
    }

    /** Groq grades reasoning as {@code low}, {@code medium} or {@code high}; without an effort the model reasons at its default. */
    private static @Nullable String groqReasoningEffort(ThinkingEffort effort) {
        return switch (effort) {
            case NONE -> null;
            case MINIMAL, LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH, XHIGH -> "high";
        };
    }

    /**
     * The H Company model as a sub-agent drives it, with thinking on or off as its effort says and, without a temperature of its own,
     * the shared one.
     */
    private ChatModel hCompanyAgentModel(String address, String modelName, int maxRetries, ChatModelEventListener listener,
                                         ModelSettings settings) {
        var hCompany = agentConfig.models().hCompany();
        requireEndpoint(hCompany.endpoint(), "HCOMPANY_ENDPOINT", address);
        return selfHostedModel(modelName, maxRetries, listener, hCompany.endpoint(), hCompany.apiKey(), null,
                settings.thinkingEffort() != ThinkingEffort.NONE, requireNonNullElse(settings.temperature(),
                        agentConfig.models().temperature()), settings.maxOutputTokens());
    }

    private static void requireEndpoint(String endpoint, String variable, String address) {
        if (endpoint.isBlank()) {
            throw new IllegalArgumentException("%s must be set to use the model '%s'".formatted(variable, address));
        }
    }

    /**
     * An OpenAI-compatible model the project hosts itself, with its thinking mode stated explicitly and a Cloud Run identity
     * token instead of a static key where the endpoint needs one.
     */
    private ChatModel selfHostedModel(String modelName, int maxRetries, ChatModelEventListener listener, @NotNull String endpoint,
                                      @NotNull String configuredApiKey, @Nullable ToolChoice toolChoice, boolean thinkingEnabled,
                                      double temperature, int maxOutputTokens) {
        // The H Company service ignores any tool choice, answering in prose with an empty tool call array.
        return selfHostedModelBuilder(modelName, maxRetries, listener, endpoint, configuredApiKey)
                .maxCompletionTokens(maxOutputTokens)
                .temperature(temperature)
                .topP(agentConfig.models().topP())
                .defaultRequestParameters(OpenAiChatRequestParameters.builder()
                        .customParameters(Map.of(CHAT_TEMPLATE_KWARGS, Map.of(ENABLE_THINKING, thinkingEnabled)))
                        .toolChoice(toolChoice)
                        .build())
                .build();
    }

    private OpenAiChatModel.OpenAiChatModelBuilder selfHostedModelBuilder(String modelName, int maxRetries,
                                                                          ChatModelEventListener listener, String endpoint,
                                                                          String configuredApiKey) {
        return OpenAiChatModel.builder()
                .baseUrl(endpoint)
                .httpClientBuilder(CloudRunCredentials.signingForCloudRun(endpoint, httpClientBuilderFor(endpoint)))
                .modelName(modelName)
                .returnThinking(true)
                .sendThinking(false)
                .maxRetries(maxRetries)
                .timeout(agentConfig.models().requestTimeout())
                .logResponses(agentConfig.models().modelLoggingEnabled())
                .apiKey(CloudRunCredentials.isServedByCloudRun(endpoint) ? IDENTITY_TOKEN_SIGNED : configuredApiKey)
                .listeners(List.of(listener));
    }

    /**
     * Qwen with thinking switched off in its chat template without an effort, and otherwise on at the reasoning effort Qwen accepts;
     * it samples as its model card gives for the mode, unless the settings name a temperature and a top-p of their own.
     */
    private ChatModel qwenModel(String address, String modelName, int maxRetries, ChatModelEventListener listener,
                                ModelSettings settings) {
        var qwen = agentConfig.models().qwen();
        requireEndpoint(qwen.endpoint(), "QWEN_ENDPOINT", address);
        var thinkingEnabled = settings.thinkingEffort() != ThinkingEffort.NONE;
        var sampling = thinkingEnabled
                ? new QwenSampling(QWEN_THINKING_TEMPERATURE, QWEN_THINKING_TOP_P, qwen.thinkingPresencePenalty())
                : new QwenSampling(QWEN_NON_THINKING_TEMPERATURE, QWEN_NON_THINKING_TOP_P, qwen.nonThinkingPresencePenalty());
        return selfHostedModelBuilder(modelName, maxRetries, listener, qwen.endpoint(), qwen.apiKey())
                .maxCompletionTokens(settings.maxOutputTokens())
                .temperature(requireNonNullElse(settings.temperature(), sampling.temperature()))
                .topP(requireNonNullElse(settings.topP(), sampling.topP()))
                .presencePenalty(sampling.presencePenalty())
                .reasoningEffort(qwenReasoningEffort(settings.thinkingEffort()))
                .defaultRequestParameters(OpenAiChatRequestParameters.builder()
                        .customParameters(Map.of(CHAT_TEMPLATE_KWARGS, Map.of(ENABLE_THINKING, thinkingEnabled)))
                        .toolChoice(REQUIRED)
                        .build())
                .build();
    }

    /** Qwen grades its reasoning as {@code low}, {@code medium} or {@code xhigh} and rejects every other effort. */
    private static @Nullable String qwenReasoningEffort(ThinkingEffort effort) {
        return switch (effort) {
            case NONE -> null;
            case MINIMAL, LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH, XHIGH -> "xhigh";
        };
    }

    /**
     * Claude on the Anthropic API, thinking adaptively at the given effort or with thinking disabled and a forced tool choice; it sends
     * no temperature, because newer Claude models such as Haiku 5.5 reject any non-default value with a 400 error.
     */
    private ChatModel anthropicApiModel(String modelName, int maxRetries, ChatModelEventListener listener, int maxOutputTokens,
                                        @Nullable AnthropicEffort adaptiveEffort) {
        String apiKey = agentConfig.models().anthropic().apiKey();
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("Anthropic API Key is missing for ANTHROPIC_API provider");
        }
        var builder = AnthropicChatModel.builder()
                .baseUrl(agentConfig.models().anthropic().endpoint())
                .apiKey(apiKey)
                .modelName(modelName)
                .maxRetries(maxRetries)
                .timeout(agentConfig.models().requestTimeout())
                .maxTokens(maxOutputTokens)
                .listeners(List.of(listener));
        // A forced tool choice makes Claude answer with the tool call and skip thinking, so a thinking model chooses its
        // tools itself. langchain4j has no effort setting, so the effort goes out as Anthropic's own output_config.
        if (adaptiveEffort == null) {
            return builder.thinkingType("disabled")
                    .returnThinking(false)
                    .sendThinking(false)
                    .toolChoice(REQUIRED)
                    .build();
        }
        return builder.thinkingType("adaptive")
                .returnThinking(true)
                .sendThinking(true)
                .customParameters(Map.of(OUTPUT_CONFIG, Map.of(EFFORT, adaptiveEffort.name().toLowerCase(Locale.ROOT))))
                .build();
    }

    /** The adaptive-thinking effort of a Claude model, or {@code null} for thinking disabled. */
    private @Nullable AnthropicEffort claudeAdaptiveEffort(String modelName, ThinkingEffort effort) {
        return switch (effort) {
            case NONE -> rejectsDisabledThinking(modelName) ? fallBackFromDisabledThinking(modelName) : null;
            case MINIMAL, LOW -> AnthropicEffort.LOW;
            case MEDIUM -> AnthropicEffort.MEDIUM;
            case HIGH -> AnthropicEffort.HIGH;
            case XHIGH -> AnthropicEffort.XHIGH;
        };
    }

    private AnthropicEffort fallBackFromDisabledThinking(String modelName) {
        if (loggedThinkingFallbacks.add(modelName)) {
            LOG.warn("Model '{}' rejects disabled thinking; falling back to adaptive thinking at effort 'low'.", modelName);
        }
        return AnthropicEffort.LOW;
    }

    /** Fable and Mythos, and Opus and Sonnet from 5.5 on, reject explicitly disabled thinking; Haiku 5.5 accepts it. */
    private static boolean rejectsDisabledThinking(String claude5ModelName) {
        var model = CLAUDE_5_MODEL.matcher(claude5ModelName);
        return model.matches() && switch (model.group(FAMILY)) {
            case "fable", "mythos" -> true;
            case "opus", "sonnet" -> minorVersionOf(model) >= DISABLED_THINKING_UNSUPPORTED_SINCE_MINOR;
            default -> false;
        };
    }

    private static int minorVersionOf(Matcher claude5Model) {
        var minorVersion = claude5Model.group(MINOR_VERSION);
        return minorVersion == null ? 0 : Integer.parseInt(minorVersion);
    }

    private static boolean isClaude5(String modelName) {
        return CLAUDE_5_MODEL.matcher(modelName).matches();
    }

    private record QwenSampling(double temperature, double topP, double presencePenalty) {
    }

    /** The provider an address prefix selects, whether it honours the image detail hint and whether it reads a PDF. */
    public enum ProviderRoute {
        CLAUDE("anthropic:", true, true),
        GEMINI_API("google-gla:", true, true),
        GEMINI_VERTEX_AI("google-vertex:", true, true),
        OPENAI_API("openai:", true, true),
        GROQ_API("groq:", true, true),
        QWEN_ENDPOINT("qwen:", false, false),
        HCOMPANY_ENDPOINT("hcompany:", false, false);

        private final String prefix;
        private final boolean imageDetailSupported;
        private final boolean pdfInputSupported;

        ProviderRoute(String prefix, boolean imageDetailSupported, boolean pdfInputSupported) {
            this.prefix = prefix;
            this.imageDetailSupported = imageDetailSupported;
            this.pdfInputSupported = pdfInputSupported;
        }

        public @NotNull String prefix() {
            return prefix;
        }

        /**
         * Whether the provider honours the image detail hint; the vLLM-served self-hosted providers ignore it, so their images are
         * downscaled before sending instead.
         */
        public boolean isImageDetailSupported() {
            return imageDetailSupported;
        }

        /** Whether the provider reads a PDF; vLLM, which serves the self-hosted providers, takes no file content. */
        public boolean isPdfInputSupported() {
            return pdfInputSupported;
        }

        /** The detail level this route's client can send for the requested one: the full detail where it knows no other. */
        public @NotNull DetailLevel acceptedDetailLevel(@NotNull DetailLevel detailLevel) {
            // LangChain4j's OpenAI client, which the openai and groq routes use, rejects every level besides low, high and auto
            boolean openAiClient = this == OPENAI_API || this == GROQ_API;
            return openAiClient && (detailLevel == DetailLevel.MEDIUM || detailLevel == DetailLevel.ULTRA_HIGH) ? DetailLevel.HIGH
                    : detailLevel;
        }
    }

    /** The address of a model, its provider prefix and its name; behind {@code anthropic:} only Claude 5 models are served. */
    public record ModelAddress(@NotNull ProviderRoute route, @NotNull String modelName) {
        public ModelAddress {
            if (modelName.isBlank()) {
                throw new IllegalArgumentException("The model address '%s%s' names no model".formatted(route.prefix, modelName));
            }
            if (route == ProviderRoute.CLAUDE && !isClaude5(modelName)) {
                throw new IllegalArgumentException(
                        "Unsupported Claude model '%s': only Claude 5 models (claude-<family>-5[-<minor version>]) are served"
                                .formatted(modelName));
            }
        }

        /** @throws IllegalArgumentException if the address has no supported provider prefix or names no model */
        public static @NotNull ModelAddress parse(@NotNull String address) {
            return Arrays.stream(ProviderRoute.values())
                    .filter(route -> address.startsWith(route.prefix))
                    .findFirst()
                    .map(route -> new ModelAddress(route, address.substring(route.prefix.length())))
                    .orElseThrow(() -> unsupportedProvider(address));
        }

        private static IllegalArgumentException unsupportedProvider(String address) {
            var prefixes = Arrays.stream(ProviderRoute.values()).map(route -> "'%s'".formatted(route.prefix)).collect(joining(", "));
            return new IllegalArgumentException("Unsupported model address '%s': expected the provider prefix %s"
                    .formatted(address, prefixes));
        }
    }

    public record GenAiModel(ChatModel chatModel) implements AutoCloseable {
        public GenAiModel(@NotNull ChatModel chatModel) {
            this.chatModel = chatModel;
        }

        @Override
        public void close() {
            if (chatModel instanceof AutoCloseable closeableModel) {
                try {
                    closeableModel.close();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    /**
     * The model settings of one agent: its thinking effort, the output cap of one response, thinking included, the sampling the
     * provider is asked for, its own default where a setting is left out, and how often a failed call is retried, the shared
     * {@code MAX_RETRIES} when left out.
     */
    public record ModelSettings(@NotNull ThinkingEffort thinkingEffort, int maxOutputTokens, @Nullable Double temperature,
                                @Nullable Double topP, @Nullable Integer maxRetries) {
        public ModelSettings {
            if (maxOutputTokens <= 0) {
                throw new IllegalArgumentException("The output cap must be positive, but was %d".formatted(maxOutputTokens));
            }
        }

        /** The settings of an agent that samples at its provider's defaults. */
        public ModelSettings(@NotNull ThinkingEffort thinkingEffort, int maxOutputTokens) {
            this(thinkingEffort, maxOutputTokens, null, null, null);
        }

        public @NotNull ModelSettings withMaxRetries(int retries) {
            return new ModelSettings(thinkingEffort, maxOutputTokens, temperature, topP, retries);
        }
    }

    /**
     * How much an agent's model thinks before it answers, on one scale for every provider; {@link #NONE} turns thinking off.
     */
    public enum ThinkingEffort {
        NONE, MINIMAL, LOW, MEDIUM, HIGH, XHIGH
    }
}
