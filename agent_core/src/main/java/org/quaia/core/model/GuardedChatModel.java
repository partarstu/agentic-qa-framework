// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.exceptions.PromptGuardException.InjectionDetected;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static java.util.stream.Collectors.joining;

/**
 * A chat model that has the prompt guard screen the newest untrusted inputs of every request before it is sent: the tool results and
 * user texts after the last model answer. A flagged input or a failed check stops the request.
 */
final class GuardedChatModel implements ChatModel, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GuardedChatModel.class);
    private static final String USER_TEXT_DESCRIPTION = "";
    private static final String TOOL_RESULT_DESCRIPTION = "Result of the execution of the tool '%s' : ";

    private final ChatModel delegate;
    private final PromptGuard promptGuard;

    GuardedChatModel(@NotNull ChatModel delegate, @NotNull PromptGuard promptGuard) {
        this.delegate = delegate;
        this.promptGuard = promptGuard;
    }

    @Override
    public ChatResponse chat(ChatRequest chatRequest, ChatRequestOptions options) {
        newestUntrustedInputs(chatRequest.messages()).forEach(this::screen);
        return delegate.chat(chatRequest, options);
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

    private void screen(UntrustedInput input) {
        if (promptGuard.isInjection(input.text(), input.description())) {
            LOG.warn("Prompt injection attack detected in {} ({} characters)", input.source(), input.text().length());
            throw new InjectionDetected("Prompt injection attack detected in %s.".formatted(input.source()));
        }
    }

    static List<UntrustedInput> newestUntrustedInputs(List<ChatMessage> messages) {
        var newestFirst = new ArrayList<UntrustedInput>();
        for (var message : messages.reversed()) {
            switch (message) {
                case ToolExecutionResultMessage toolResult -> newestFirst.add(new UntrustedInput(
                        "the result of the tool '%s'".formatted(toolResult.toolName()),
                        TOOL_RESULT_DESCRIPTION.formatted(toolResult.toolName()), textOf(toolResult.contents())));
                case UserMessage userMessage ->
                        newestFirst.add(new UntrustedInput("the user text", USER_TEXT_DESCRIPTION, textOf(userMessage.contents())));
                case AiMessage _ when !newestFirst.isEmpty() -> {
                    return newestFirst.reversed();
                }
                default -> {
                }
            }
        }
        return newestFirst.reversed();
    }

    private static String textOf(Collection<Content> contents) {
        return contents.stream()
                .<String>mapMulti((content, texts) -> {
                    if (content instanceof TextContent textContent) {
                        texts.accept(textContent.text());
                    }
                })
                .collect(joining());
    }

    record UntrustedInput(String source, String description, String text) {
    }
}
