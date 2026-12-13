// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.data.message.*;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.googleai.GoogleAiGeminiTokenUsage;
import dev.langchain4j.model.openai.OpenAiTokenUsage;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.security.SecretRegistry;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.TokenUsageRecord;

import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static java.lang.System.nanoTime;
import static java.util.Optional.ofNullable;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.quaia.core.utils.CommonUtils.isBlank;
import static org.quaia.core.utils.CommonUtils.isNotBlank;

/**
 * Logs the traffic of one sub-agent's model and accounts for what it costs. One instance is created per sub-agent
 * model, so every token and every call duration is attributed to the operation it belongs to.
 */
public class ChatModelEventListener implements ChatModelListener {
    private static final Logger LOG = LoggerFactory.getLogger(ChatModelEventListener.class);
    private static final String MESSAGE_SEPARATOR = "---------------------------------------------------------------------";
    private static final String REQUEST_START_NANOS_ATTRIBUTE = "request.start.nanos";
    private static final String UNKNOWN_MODEL = "Unknown";

    private final BudgetManager budgetManager;
    private final GenAiMetrics metrics;
    private final String operationName;
    private final String providerName;
    private final String requestModel;
    private final String configuredModel;
    private final String serverAddress;

    /** A listener of a model configured by its bare id. */
    public ChatModelEventListener(@NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics,
                                  @NotNull String operationName, @NotNull String providerName,
                                  @NotNull String requestModel, @Nullable String serverAddress) {
        this(budgetManager, metrics, operationName, providerName, requestModel, requestModel, serverAddress);
    }

    /**
     * @param requestModel    the model id sent to the provider
     * @param configuredModel the model as the agent configured it, e.g. with its provider prefix
     */
    public ChatModelEventListener(@NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics,
                                  @NotNull String operationName, @NotNull String providerName,
                                  @NotNull String requestModel, @NotNull String configuredModel, @Nullable String serverAddress) {
        this.budgetManager = budgetManager;
        this.metrics = metrics;
        this.operationName = operationName;
        this.providerName = providerName;
        this.requestModel = requestModel;
        this.configuredModel = configuredModel;
        this.serverAddress = serverAddress;
    }

    @Override
    public void onResponse(ChatModelResponseContext responseContext) {
        var chatResponse = responseContext.chatResponse();
        logResponseContent(chatResponse);

        long durationMillis = elapsedMillis(responseContext.attributes()).orElse(0L);
        recordUsage(chatResponse, durationMillis);
    }

    private static void logResponseContent(ChatResponse chatResponse) {
        var aiMessage = chatResponse.aiMessage();
        if (isNotBlank(aiMessage.text())) {
            logWithSeparator("Received model text response", aiMessage.text());
        }
        if (isNotBlank(aiMessage.thinking())) {
            logWithSeparator("Received model thoughts", aiMessage.thinking());
        }
        if (!aiMessage.toolExecutionRequests().isEmpty()) {
            logWithSeparator("Received tool execution requests", aiMessage.toolExecutionRequests().toString());
        }

        if (isBlank(aiMessage.text()) && isBlank(aiMessage.thinking()) && aiMessage.toolExecutionRequests().isEmpty()) {
            LOG.warn("Got an empty response from the model. Original Response: {}", chatResponse);
        }
    }

    /**
     * Turns the response into the record of one model request, which feeds the log line, the call-duration metric and - once the
     * task finishes - the usage artifact and the token metrics; a response without token counts still counts as a request.
     */
    private void recordUsage(ChatResponse chatResponse, long durationMillis) {
        ChatResponseMetadata metadata = chatResponse.metadata();
        var responseModel = metadata != null && metadata.modelName() != null ? metadata.modelName() : UNKNOWN_MODEL;
        TokenUsage tokenUsage = metadata != null ? metadata.tokenUsage() : null;
        if (tokenUsage == null) {
            LOG.debug("Got a response without token usage from operation '{}' (model '{}'), call duration = {} ms",
                    operationName, responseModel, durationMillis);
        }
        var counts = ProviderTokenCounts.of(tokenUsage);
        var callUsage = new TokenUsageRecord(operationName, providerName, requestModel, configuredModel, responseModel, serverAddress, 1,
                counts.inputTokens(), counts.outputTokens(), counts.cacheReadTokens(), counts.cacheWriteTokens(),
                chatResponse.aiMessage().toolExecutionRequests().size(), durationMillis);
        metrics.recordOperationDuration(callUsage.toAttributes(), durationMillis);
        var accumulated = budgetManager.consumeTokens(callUsage);
        LOG.debug("Model call finished: {}. Accumulated for this operation: {}", callUsage.toLogLine(), accumulated.toLogLine());
    }

    @Override
    public void onRequest(ChatModelRequestContext requestContext) {
        requestContext.attributes().put(REQUEST_START_NANOS_ATTRIBUTE, nanoTime());
        var chatRequest = requestContext.chatRequest();
        var messages = chatRequest.messages();

        LOG.debug("Sending {} messages to the model", messages.size());
        if (messages.size() > 2) {
            // System and user messages were already logged on the first request. Log only the messages which were sent,
            // i.e. every message that follows the last AiMessage (which may be multiple when the model issued
            // several tool calls in one response).
            var lastMessageToSkipIndex = IntStream.range(0, messages.size()).boxed()
                    .sorted(Comparator.reverseOrder())
                    .filter(i -> messages.get(i) instanceof AiMessage)
                    .findFirst()
                    .orElse(1);
            messages.subList(lastMessageToSkipIndex + 1, messages.size()).forEach(ChatModelEventListener::logMessage);
        } else {
            // That's the first request to the model, we log both user and system messages
            messages.forEach(ChatModelEventListener::logMessage);
        }
    }

    /** The duration of the whole non-streamed round trip rather than the time to the first token. */
    private static Optional<Long> elapsedMillis(@NotNull Map<Object, Object> attributes) {
        return ofNullable(attributes.get(REQUEST_START_NANOS_ATTRIBUTE))
                .filter(Long.class::isInstance)
                .map(Long.class::cast)
                .map(startNanos -> NANOSECONDS.toMillis(nanoTime() - startNanos));
    }

    private static void logWithSeparator(String typeOfMessage, String content) {
        // Prompts and tool results are logged verbatim, so a secret that slipped into one is replaced by its placeholder.
        LOG.debug("{}:\n{}\n{}\n{}", typeOfMessage, MESSAGE_SEPARATOR, SecretRegistry.global().redact(content), MESSAGE_SEPARATOR);
    }

    private static void logMessage(ChatMessage chatMessage) {
        switch (chatMessage) {
            case SystemMessage systemMessage -> logWithSeparator("Sending a System Message", systemMessage.text());
            case UserMessage userMessage -> logUserMessage(userMessage);
            case ToolExecutionResultMessage toolResult ->
                    logWithSeparator("Sending results of '%s' tool execution".formatted(toolResult.toolName()), toolResult.text());
            case CustomMessage customMessage -> logWithSeparator("Sending custom message", customMessage.toString());
            default -> {
                // Not logging other message types
            }
        }
    }

    private static void logUserMessage(UserMessage userMessage) {
        userMessage.contents().forEach(content -> {
            if (content instanceof TextContent textContent) {
                logWithSeparator("Sending a User Message with Text", textContent.text());
            } else {
                LOG.debug("Sending a User Message with <{}> content type", content.type());
            }
        });
    }

    @Override
    public void onError(ChatModelErrorContext errorContext) {
        Throwable error = errorContext.error();
        Map<Object, Object> attributes = errorContext.attributes();
        var durationInfo = elapsedMillis(attributes)
                .map(" after %d ms"::formatted)
                .orElse("");
        if (error != null) {
            String message = "Chat model invocation failed%s: %s".formatted(durationInfo, error.toString());
            LOG.error(message, error);
        } else {
            LOG.error("Chat model invocation failed{} without a propagated error. Error context attributes: {}", durationInfo, attributes);
        }
    }

    /**
     * The token counts of one model response with one meaning for every provider: the input count includes the tokens read from and
     * written to the provider's cache. LangChain4j passes each provider's own counts on, and Anthropic, unlike Gemini and OpenAI, leaves
     * the cached tokens out of its input count.
     */
    record ProviderTokenCounts(int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens) {
        static final ProviderTokenCounts NONE = new ProviderTokenCounts(0, 0, 0, 0);

        static @NotNull ProviderTokenCounts of(@Nullable TokenUsage tokenUsage) {
            return switch (tokenUsage) {
                case null -> NONE;
                case AnthropicTokenUsage anthropic -> {
                    var cacheRead = orZero(anthropic.cacheReadInputTokens());
                    var cacheWrite = orZero(anthropic.cacheCreationInputTokens());
                    yield new ProviderTokenCounts(orZero(anthropic.inputTokenCount()) + cacheRead + cacheWrite,
                            orZero(anthropic.outputTokenCount()), cacheRead, cacheWrite);
                }
                case GoogleAiGeminiTokenUsage gemini -> withCacheRead(gemini, orZero(gemini.cachedContentTokenCount()));
                case OpenAiTokenUsage openAi -> withCacheRead(openAi,
                        openAi.inputTokensDetails() == null ? 0 : orZero(openAi.inputTokensDetails().cachedTokens()));
                default -> withCacheRead(tokenUsage, 0);
            };
        }

        private static ProviderTokenCounts withCacheRead(TokenUsage tokenUsage, int cacheRead) {
            return new ProviderTokenCounts(orZero(tokenUsage.inputTokenCount()), orZero(tokenUsage.outputTokenCount()), cacheRead, 0);
        }

        private static int orZero(@Nullable Integer value) {
            return value != null ? value : 0;
        }
    }
}