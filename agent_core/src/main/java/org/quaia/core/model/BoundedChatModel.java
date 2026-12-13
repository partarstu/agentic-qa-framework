// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiTokenCountEstimator;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.manager.BudgetManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;

import static dev.langchain4j.model.ModelProvider.GOOGLE_AI_GEMINI;
import static dev.langchain4j.model.ModelProvider.GOOGLE_GENAI;
import static dev.langchain4j.model.ModelProvider.GOOGLE_VERTEX_AI_GEMINI;

/**
 * A chat model that keeps every request within the run limits of its task and inside the model's context window: before a request it
 * checks the task's time, token, tool-call and request budgets, and when the request would fill more than 90% of the window it first
 * clears the results of all but the newest tool calls and, if that is not enough, drops the oldest model turns, while the instructions, the
 * first user message and the newest turn stay. Video and audio files go only to a provider that takes them.
 */
final class BoundedChatModel implements ChatModel, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(BoundedChatModel.class);
    private static final double WINDOW_FILL_LIMIT = 0.9;
    // A local tokenizer whose counts are close enough to every provider's for a bound with 10% headroom.
    private static final OpenAiTokenCountEstimator TOKEN_ESTIMATOR = new OpenAiTokenCountEstimator("gpt-4o");
    // An image or document is priced by its size, which the request does not reveal; a full-size image costs about this much.
    private static final int NON_TEXT_CONTENT_TOKENS = 1_600;
    private static final int MESSAGE_OVERHEAD_TOKENS = 4;
    // The newest results stay readable, so the model keeps its working set while older calls stay on record without their output.
    private static final int KEPT_TOOL_RESULTS = 6;
    static final String CLEARED_TOOL_RESULT = "[tool result cleared]";
    static final String LEFT_OUT_MEDIA = "[video or audio file left out: the model cannot take it]";
    private static final Set<ModelProvider> VIDEO_AND_AUDIO_PROVIDERS = EnumSet.of(GOOGLE_AI_GEMINI, GOOGLE_GENAI, GOOGLE_VERTEX_AI_GEMINI);

    private final ChatModel delegate;
    private final BudgetManager budgetManager;
    private final IntSupplier contextWindow;

    BoundedChatModel(@NotNull ChatModel delegate, @NotNull BudgetManager budgetManager, @NotNull IntSupplier contextWindow) {
        this.delegate = delegate;
        this.budgetManager = budgetManager;
        this.contextWindow = contextWindow;
    }

    @Override
    public ChatResponse chat(ChatRequest chatRequest, ChatRequestOptions options) {
        budgetManager.checkAllBudgets();
        budgetManager.checkRequestLimit();
        return delegate.chat(insideContextWindow(withMediaTheProviderTakes(chatRequest)), options);
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return delegate.defaultRequestParameters();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    @Override
    public ModelProvider provider() {
        return delegate.provider();
    }

    @Override
    public void close() throws Exception {
        if (delegate instanceof AutoCloseable closeableDelegate) {
            closeableDelegate.close();
        }
    }

    /** The request without its video and audio files when the provider takes neither, since it would reject the whole request. */
    private ChatRequest withMediaTheProviderTakes(ChatRequest chatRequest) {
        var messages = chatRequest.messages();
        if (VIDEO_AND_AUDIO_PROVIDERS.contains(provider()) || messages.stream().noneMatch(BoundedChatModel::hasVideoOrAudio)) {
            return chatRequest;
        }
        // Every request repeats the history, so only the request that brings the files says that they are left out.
        if (hasVideoOrAudio(messages.getLast())) {
            LOG.warn("Leaving out the video and audio files of the request: the model provider {} takes neither", provider());
        }
        var kept = messages.stream()
                .map(message -> message instanceof UserMessage user && hasVideoOrAudio(user) ? withoutVideoAndAudio(user) : message)
                .toList();
        return chatRequest.toBuilder().messages(kept).build();
    }

    private static boolean hasVideoOrAudio(ChatMessage message) {
        return message instanceof UserMessage user && user.contents().stream().anyMatch(BoundedChatModel::isVideoOrAudio);
    }

    private static boolean isVideoOrAudio(Content content) {
        return content instanceof VideoContent || content instanceof AudioContent;
    }

    private static UserMessage withoutVideoAndAudio(UserMessage message) {
        var contents = message.contents().stream().filter(content -> !isVideoOrAudio(content)).toList();
        return message.toBuilder().contents(contents.isEmpty() ? List.of(TextContent.from(LEFT_OUT_MEDIA)) : contents).build();
    }

    private ChatRequest insideContextWindow(ChatRequest chatRequest) {
        int window = contextWindow.getAsInt();
        var tokenLimit = (int) (window * WINDOW_FILL_LIMIT);
        var messages = chatRequest.messages();
        var bounded = withinTokens(messages, tokenLimit);
        if (bounded == messages) {
            return chatRequest;
        }
        LOG.info("Bounded a request of {} messages to {} messages to keep it inside {} tokens of the model's context window of {}",
                messages.size(), bounded.size(), tokenLimit, window);
        return chatRequest.toBuilder().messages(bounded).build();
    }

    /**
     * The messages, unchanged when they fit the limit; otherwise with the results of all but the newest tool calls cleared and, if
     * that is not enough, without as many of the oldest model turns as needed. The newest turn always stays, so a request whose newest
     * turn alone is too large goes out as it is and the provider decides.
     */
    static List<ChatMessage> withinTokens(@NotNull List<ChatMessage> messages, int tokenLimit) {
        if (tokensOf(messages) <= tokenLimit) {
            return messages;
        }
        var cleared = withOldToolResultsCleared(messages);
        int tokens = tokensOf(cleared);
        if (tokens <= tokenLimit) {
            return cleared;
        }
        int firstTurn = indexOfFirstModelTurn(cleared);
        var turnStarts = new ArrayList<Integer>();
        for (int i = firstTurn; i < cleared.size(); i++) {
            if (cleared.get(i) instanceof AiMessage) {
                turnStarts.add(i);
            }
        }
        int droppedTurns = 0;
        while (tokens > tokenLimit && droppedTurns < turnStarts.size() - 1) {
            tokens -= tokensOf(cleared.subList(turnStarts.get(droppedTurns), turnStarts.get(droppedTurns + 1)));
            droppedTurns++;
        }
        if (droppedTurns == 0) {
            return cleared;
        }
        var kept = new ArrayList<>(cleared.subList(0, firstTurn));
        kept.addAll(cleared.subList(turnStarts.get(droppedTurns), cleared.size()));
        return kept;
    }

    private static List<ChatMessage> withOldToolResultsCleared(List<ChatMessage> messages) {
        int toolResults = (int) messages.stream().filter(ToolExecutionResultMessage.class::isInstance).count();
        int toClear = toolResults - KEPT_TOOL_RESULTS;
        var cleared = new ArrayList<ChatMessage>(messages.size());
        for (var message : messages) {
            if (toClear > 0 && message instanceof ToolExecutionResultMessage toolResult) {
                cleared.add(ToolExecutionResultMessage.from(toolResult.id(), toolResult.toolName(), CLEARED_TOOL_RESULT));
                toClear--;
            } else {
                cleared.add(message);
            }
        }
        return cleared;
    }

    private static int indexOfFirstModelTurn(List<ChatMessage> messages) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof AiMessage) {
                return i;
            }
        }
        return messages.size();
    }

    private static int tokensOf(List<ChatMessage> messages) {
        return messages.stream().mapToInt(BoundedChatModel::estimatedTokens).sum();
    }

    static int estimatedTokens(@NotNull ChatMessage message) {
        return MESSAGE_OVERHEAD_TOKENS + switch (message) {
            case SystemMessage system -> textTokens(system.text());
            case UserMessage user -> contentTokens(user.contents());
            case ToolExecutionResultMessage toolResult -> textTokens(toolResult.toolName()) + contentTokens(toolResult.contents());
            case AiMessage ai -> textTokens(ai.text()) + ai.toolExecutionRequests().stream()
                    .mapToInt(request -> textTokens(request.name()) + textTokens(request.arguments()))
                    .sum();
            default -> textTokens(message.toString());
        };
    }

    private static int contentTokens(Collection<Content> contents) {
        return contents.stream()
                .mapToInt(content -> content instanceof TextContent text ? textTokens(text.text()) : NON_TEXT_CONTENT_TOKENS)
                .sum();
    }

    private static int textTokens(String text) {
        return text == null || text.isEmpty() ? 0 : TOKEN_ESTIMATOR.estimateTokenCountInText(text);
    }
}
