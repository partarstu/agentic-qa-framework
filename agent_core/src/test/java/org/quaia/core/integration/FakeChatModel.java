// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static java.util.stream.Collectors.joining;

/**
 * A fake LLM that answers every request from a {@link Script}, which may branch on the round and the tool results so far, or from
 * {@link #answering queued messages}, and records each request. Every answer carries a fixed {@link TokenUsage} and passes the
 * listener callbacks, so that the real tool loop, tools and budget accounting run as with a real model.
 */
public class FakeChatModel implements ChatModel {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String MODEL_NAME = "scripted-model";
    public static final int INPUT_TOKENS_PER_RESPONSE = 7;
    public static final int OUTPUT_TOKENS_PER_RESPONSE = 3;

    /**
     * A single scripted decision: the tool to call, its JSON arguments and the call batched after it in the same response,
     * if any. A decision created via {@link #plainText} carries no tool name and makes the model answer with plain text
     * instead, ending the tool-calling loop the way a real LLM going off-script would.
     */
    public record ScriptedToolCall(String toolName, String argumentsJson, @Nullable ScriptedToolCall batchedCall) {

        public ScriptedToolCall(String toolName, String argumentsJson) {
            this(toolName, argumentsJson, null);
        }

        /** A call of the tool with the arguments written as JSON. */
        public static ScriptedToolCall toolCall(@NotNull String toolName, @NotNull Map<String, ?> arguments) {
            try {
                return new ScriptedToolCall(toolName, JSON.writeValueAsString(arguments));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Could not write the arguments of %s".formatted(toolName), e);
            }
        }

        public static ScriptedToolCall plainText(@NotNull String text) {
            return new ScriptedToolCall(null, text);
        }

        /** Appends {@code next} to this decision's batch, so that the model returns all of them in one response. */
        public ScriptedToolCall batchedWith(@NotNull ScriptedToolCall next) {
            return new ScriptedToolCall(toolName, argumentsJson, batchedCall == null ? next : batchedCall.batchedWith(next));
        }

        public boolean isPlainText() {
            return toolName == null;
        }
    }

    /**
     * Chooses the next tool call for the current agent invocation. Unlike a fixed list, an implementation can branch on
     * the round index and on the tool results already produced in this invocation.
     */
    @FunctionalInterface
    public interface Script {
        ScriptedToolCall nextCall(@NotNull String userText, int round, @NotNull List<ToolExecutionResultMessage> priorResults);
    }

    private final List<ChatModelListener> listeners;
    private final Function<ChatRequest, AiMessage> answers;
    private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();

    public FakeChatModel(@NotNull Script script) {
        this(script, List.of());
    }

    public FakeChatModel(@NotNull Script script, @NotNull List<ChatModelListener> listeners) {
        this(listeners, request -> scriptedAnswer(script, request));
    }

    private FakeChatModel(@NotNull List<ChatModelListener> listeners, @NotNull Function<ChatRequest, AiMessage> answers) {
        this.listeners = List.copyOf(listeners);
        this.answers = answers;
    }

    /** A model that answers each request with the next of the given messages and fails once they are used up. */
    public static @NotNull FakeChatModel answering(@NotNull AiMessage... answers) {
        var queue = new ConcurrentLinkedQueue<>(List.of(answers));
        return new FakeChatModel(List.of(), _ -> {
            var answer = queue.poll();
            if (answer == null) {
                throw new IllegalStateException("The scripted model has no queued answer left");
            }
            return answer;
        });
    }

    /** The requests the model answered, in their order. */
    public @NotNull List<ChatRequest> requests() {
        return List.copyOf(requests);
    }

    @Override
    public List<ChatModelListener> listeners() {
        return listeners;
    }

    @Override
    public ChatResponse doChat(ChatRequest chatRequest) {
        RequestCapture.recordIfActive(chatRequest);
        requests.add(chatRequest);
        return response(answers.apply(chatRequest));
    }

    private static AiMessage scriptedAnswer(Script script, ChatRequest chatRequest) {
        List<ChatMessage> messages = chatRequest.messages();
        String userText = firstUserText(messages);
        List<ToolExecutionResultMessage> priorResults = messages.stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
        int round = priorResults.size();
        ScriptedToolCall call = script.nextCall(userText, round, priorResults);
        if (call == null) {
            throw new IllegalStateException("Scripted model produced no tool call at round %d for user message: %s"
                    .formatted(round, userText));
        }
        if (call.isPlainText()) {
            return AiMessage.from(call.argumentsJson());
        }
        List<ToolExecutionRequest> toolRequests = new ArrayList<>();
        for (var batchedCall = call; batchedCall != null; batchedCall = batchedCall.batchedCall()) {
            toolRequests.add(ToolExecutionRequest.builder()
                    .id("scripted-call-%d".formatted(round + toolRequests.size()))
                    .name(batchedCall.toolName())
                    .arguments(batchedCall.argumentsJson())
                    .build());
        }
        return AiMessage.from(toolRequests);
    }

    private static ChatResponse response(@NotNull AiMessage aiMessage) {
        return ChatResponse.builder()
                .aiMessage(aiMessage)
                .modelName(MODEL_NAME)
                .tokenUsage(new TokenUsage(INPUT_TOKENS_PER_RESPONSE, OUTPUT_TOKENS_PER_RESPONSE))
                .build();
    }

    /**
     * Adapts a simple per-user-message sequence of calls (indexed by round) into a {@link Script}, for linear scripts
     * that don't need to branch. The sequence chosen for an invocation is keyed by its first user message, so one shared
     * model instance can serve every step and precondition of a test case.
     */
    public static Script ofSequence(@NotNull Function<String, List<ScriptedToolCall>> sequenceByUserMessage) {
        return (userText, round, priorResults) -> {
            List<ScriptedToolCall> sequence = sequenceByUserMessage.apply(userText);
            if (sequence == null || sequence.isEmpty()) {
                throw new IllegalStateException("No scripted tool calls were provided for user message: %s".formatted(userText));
            }
            if (round >= sequence.size()) {
                throw new IllegalStateException(("Scripted model ran out of tool calls at round %d (sequence size %d) for " +
                        "user message: %s").formatted(round, sequence.size(), userText));
            }
            return sequence.get(round);
        };
    }

    // A user message of several parts is read as its text parts, one per line, so that a script can key on any of them.
    private static String firstUserText(List<ChatMessage> messages) {
        return messages.stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .map(message -> message.contents().stream()
                        .filter(TextContent.class::isInstance)
                        .map(content -> ((TextContent) content).text())
                        .collect(joining("\n")))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No user message found in the chat request"));
    }
}
