// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.googleai.GoogleAiGeminiTokenUsage;
import dev.langchain4j.model.openai.OpenAiTokenUsage;
import dev.langchain4j.model.output.TokenUsage;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ChatModelEventListener.ProviderTokenCounts;
import org.quaia.core.telemetry.GenAiMetrics;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.telemetry.GenAiAttributes.OPERATION_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.PROVIDER_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.REQUEST_MODEL;
import static org.quaia.core.telemetry.GenAiAttributes.RESPONSE_MODEL;
import static org.quaia.core.telemetry.GenAiAttributes.SERVER_ADDRESS;

class ChatModelEventListenerTest {

    private BudgetManager budgetManager;
    private GenAiMetrics metrics;
    private ChatModelEventListener listener;

    @BeforeEach
    void setUp() {
        budgetManager = new BudgetManager(new AgentConfig());
        budgetManager.reset();
        metrics = mock(GenAiMetrics.class);
        listener = new ChatModelEventListener(budgetManager, metrics, "execute_test_step", "openai", "gpt-test", "api.example.org");
    }

    @Test
    void onResponse_shouldLogAndConsumeTokens() {
        ChatModelResponseContext responseContext = mock(ChatModelResponseContext.class);
        ChatResponse chatResponse = mock(ChatResponse.class);
        AiMessage aiMessage = AiMessage.from("response text");
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .modelName("test-model")
                .tokenUsage(new TokenUsage(10, 20))
                .build();

        when(responseContext.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(aiMessage);
        when(chatResponse.metadata()).thenReturn(metadata);

        budgetManager.callInTask("task-1", () -> {
            listener.onResponse(responseContext);
            return null;
        });

        assertThat(budgetManager.releaseTask("task-1")).singleElement()
                .satisfies(usage -> assertThat(usage.inputTokens()).isEqualTo(10))
                .satisfies(usage -> assertThat(usage.outputTokens()).isEqualTo(20));
    }

    @Test
    void onResponse_shouldRecordTheUsageOfItsOwnOperation() {
        ChatModelResponseContext responseContext = mock(ChatModelResponseContext.class);
        ChatResponse chatResponse = mock(ChatResponse.class);
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .modelName("gpt-test-0815")
                .tokenUsage(new TokenUsage(10, 20))
                .build();

        when(responseContext.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(AiMessage.from("response text"));
        when(chatResponse.metadata()).thenReturn(metadata);

        listener.onResponse(responseContext);

        var attributes = Attributes.builder()
                .put(OPERATION_NAME, "execute_test_step")
                .put(PROVIDER_NAME, "openai")
                .put(REQUEST_MODEL, "gpt-test")
                .put(RESPONSE_MODEL, "gpt-test-0815")
                .put(SERVER_ADDRESS, "api.example.org")
                .build();
        verify(metrics).recordOperationDuration(eq(attributes), anyLong());
        verifyNoMoreInteractions(metrics);
    }

    @Test
    void onResponse_shouldCountTheRequestTheToolCallsAndTheNormalisedCacheTokensOfTheResponse() {
        ChatModelResponseContext responseContext = mock(ChatModelResponseContext.class);
        ChatResponse chatResponse = mock(ChatResponse.class);
        var toolCalls = List.of(
                ToolExecutionRequest.builder().id("1").name("search").arguments("{}").build(),
                ToolExecutionRequest.builder().id("2").name("report_activity").arguments("{}").build());
        var anthropicUsage = AnthropicTokenUsage.builder()
                .inputTokenCount(100)
                .outputTokenCount(20)
                .cacheReadInputTokens(300)
                .cacheCreationInputTokens(50)
                .build();
        when(responseContext.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(AiMessage.from(toolCalls));
        when(chatResponse.metadata()).thenReturn(ChatResponseMetadata.builder().modelName("claude").tokenUsage(anthropicUsage).build());

        budgetManager.callInTask("task-1", () -> {
            listener.onResponse(responseContext);
            listener.onResponse(responseContext);
            return null;
        });

        assertThat(budgetManager.releaseTask("task-1")).singleElement().satisfies(usage -> {
            assertThat(usage.requests()).isEqualTo(2);
            assertThat(usage.toolCalls()).isEqualTo(4);
            assertThat(usage.inputTokens()).isEqualTo(900);
            assertThat(usage.cachedTokens()).isEqualTo(600);
            assertThat(usage.cacheWriteTokens()).isEqualTo(100);
            assertThat(usage.uncachedInputTokens()).isEqualTo(200);
            assertThat(usage.outputTokens()).isEqualTo(40);
        });
    }

    @Test
    void onResponse_shouldStillCountTheRequest_whenTheResponseCarriesNoMetadata() {
        ChatModelResponseContext responseContext = mock(ChatModelResponseContext.class);
        ChatResponse chatResponse = mock(ChatResponse.class);
        when(responseContext.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(AiMessage.from("text"));

        budgetManager.callInTask("task-1", () -> {
            listener.onResponse(responseContext);
            return null;
        });

        assertThat(budgetManager.releaseTask("task-1")).singleElement().satisfies(usage -> {
            assertThat(usage.requests()).isEqualTo(1);
            assertThat(usage.totalTokens()).isZero();
            assertThat(usage.responseModel()).isEqualTo("Unknown");
        });
    }

    @Test
    void onResponse_shouldHandleThinkingAndToolRequests() {
        ChatModelResponseContext responseContext = mock(ChatModelResponseContext.class);
        ChatResponse chatResponse = mock(ChatResponse.class);

        ToolExecutionRequest toolRequest = ToolExecutionRequest.builder()
                .id("1")
                .name("test-tool")
                .arguments("{}")
                .build();

        AiMessage aiMessage = AiMessage.builder()
                .text("text")
                .thinking("thinking")
                .toolExecutionRequests(Collections.singletonList(toolRequest))
                .build();
        ChatResponseMetadata metadata = ChatResponseMetadata.builder().build();

        when(responseContext.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(aiMessage);
        when(chatResponse.metadata()).thenReturn(metadata);

        listener.onResponse(responseContext);
    }

    @Test
    void onResponse_shouldHandleEmptyResponse() {
        ChatModelResponseContext responseContext = mock(ChatModelResponseContext.class);
        ChatResponse chatResponse = mock(ChatResponse.class);
        AiMessage aiMessage = AiMessage.from("");

        when(responseContext.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(aiMessage);
        when(chatResponse.metadata()).thenReturn(ChatResponseMetadata.builder().build());

        listener.onResponse(responseContext);
    }

    @Test
    void onRequest_shouldLogMessages() {
        ChatModelRequestContext requestContext = mock(ChatModelRequestContext.class);
        ChatRequest chatRequest = mock(ChatRequest.class);

        List<ChatMessage> messages = List.of(
                SystemMessage.from("sys"),
                UserMessage.from("user")
        );

        when(requestContext.chatRequest()).thenReturn(chatRequest);
        when(chatRequest.messages()).thenReturn(messages);

        listener.onRequest(requestContext);
    }

    @Test
    void onRequest_shouldLogLatestMessageWhenMoreThanTwo() {
        ChatModelRequestContext requestContext = mock(ChatModelRequestContext.class);
        ChatRequest chatRequest = mock(ChatRequest.class);

        List<ChatMessage> messages = List.of(
                SystemMessage.from("sys"),
                UserMessage.from("user"),
                AiMessage.from("ai"),
                ToolExecutionResultMessage.from("1", "tool", "result")
        );

        when(requestContext.chatRequest()).thenReturn(chatRequest);
        when(chatRequest.messages()).thenReturn(messages);

        listener.onRequest(requestContext);
    }

    @Test
    void logMessage_shouldHandleDifferentMessageTypes() {
        ChatModelRequestContext requestContext = mock(ChatModelRequestContext.class);
        ChatRequest chatRequest = mock(ChatRequest.class);

        when(requestContext.chatRequest()).thenReturn(chatRequest);

        when(chatRequest.messages()).thenReturn(List.of(SystemMessage.from("sys")));
        listener.onRequest(requestContext);

        when(chatRequest.messages()).thenReturn(List.of(UserMessage.from("user")));
        listener.onRequest(requestContext);

        when(chatRequest.messages()).thenReturn(List.of(ToolExecutionResultMessage.from("1", "tool", "res")));
        listener.onRequest(requestContext);

        UserMessage complexUserMessage = UserMessage.from(TextContent.from("text"), ImageContent.from("base64", "image/png"));
        when(chatRequest.messages()).thenReturn(List.of(complexUserMessage));
        listener.onRequest(requestContext);
    }

    @Test
    void onError_shouldLog() {
        ChatModelErrorContext errorContext = mock(ChatModelErrorContext.class);
        when(errorContext.error()).thenReturn(new RuntimeException("test error"));
        when(errorContext.attributes()).thenReturn(Map.of("my-attribute", "val"));

        listener.onError(errorContext);
    }

    @Test
    void onRequest_shouldLogTheContent_whenTheOperationIsNotTheTestCaseExtraction() {
        var loggedMessages = loggedMessagesOf(ChatModelEventListener.class,
                () -> listener.onRequest(requestWith(UserMessage.from("Click the 'Save' button"))));

        assertThat(loggedMessages).anyMatch(message -> message.contains("Click the 'Save' button"));
    }

    private static ChatModelRequestContext requestWith(ChatMessage message) {
        var requestContext = mock(ChatModelRequestContext.class);
        var chatRequest = mock(ChatRequest.class);
        when(requestContext.chatRequest()).thenReturn(chatRequest);
        when(chatRequest.messages()).thenReturn(List.of(message));
        return requestContext;
    }

    private static ChatModelResponseContext responseWith(AiMessage aiMessage) {
        var responseContext = mock(ChatModelResponseContext.class);
        var chatResponse = mock(ChatResponse.class);
        when(responseContext.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(aiMessage);
        return responseContext;
    }

    @Nested
    class ProviderTokenCountsTests {
        @Test
        void of_shouldAddTheAnthropicCacheReadAndWriteTokensToItsInput() {
            var tokenUsage = AnthropicTokenUsage.builder()
                    .inputTokenCount(10)
                    .outputTokenCount(20)
                    .cacheReadInputTokens(7)
                    .cacheCreationInputTokens(4)
                    .build();

            assertThat(ProviderTokenCounts.of(tokenUsage)).isEqualTo(new ProviderTokenCounts(21, 20, 7, 4));
        }

        @Test
        void of_shouldKeepTheGeminiInputWhichAlreadyHoldsTheCachedContentTokens() {
            var tokenUsage = GoogleAiGeminiTokenUsage.builder()
                    .inputTokenCount(10)
                    .outputTokenCount(20)
                    .cachedContentTokenCount(5)
                    .build();

            assertThat(ProviderTokenCounts.of(tokenUsage)).isEqualTo(new ProviderTokenCounts(10, 20, 5, 0));
        }

        @Test
        void of_shouldKeepTheOpenAiInputWhichAlreadyHoldsTheCachedTokens() {
            var tokenUsage = OpenAiTokenUsage.builder()
                    .inputTokenCount(10)
                    .outputTokenCount(20)
                    .inputTokensDetails(OpenAiTokenUsage.InputTokensDetails.builder().cachedTokens(3).build())
                    .build();

            assertThat(ProviderTokenCounts.of(tokenUsage)).isEqualTo(new ProviderTokenCounts(10, 20, 3, 0));
        }

        @Test
        void of_shouldReportNoCache_whenTheProviderReportsNone() {
            assertThat(ProviderTokenCounts.of(new TokenUsage(10, 20))).isEqualTo(new ProviderTokenCounts(10, 20, 0, 0));
            assertThat(ProviderTokenCounts.of(OpenAiTokenUsage.builder().inputTokenCount(10).build()))
                    .isEqualTo(new ProviderTokenCounts(10, 0, 0, 0));
            assertThat(ProviderTokenCounts.of(AnthropicTokenUsage.builder().inputTokenCount(10).outputTokenCount(2).build()))
                    .isEqualTo(new ProviderTokenCounts(10, 2, 0, 0));
        }

        @Test
        void of_shouldBeAllZero_whenTheResponseHasNoUsage() {
            assertThat(ProviderTokenCounts.of(null)).isEqualTo(ProviderTokenCounts.NONE);
        }
    }
}
