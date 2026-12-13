// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.langchain4j.model.ModelProvider.ANTHROPIC;
import static dev.langchain4j.model.ModelProvider.OPEN_AI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

@ExtendWith(MockitoExtension.class)
class BoundedChatModelTest {
    private static final SystemMessage INSTRUCTIONS = SystemMessage.from("You create incidents.");
    private static final UserMessage TASK = UserMessage.from("Create an incident for TC-1.");
    private static final ChatRequestOptions OPTIONS = ChatRequestOptions.builder().build();
    private static final VideoContent VIDEO = VideoContent.from("dmlkZW8=", "video/webm");
    private static final AudioContent AUDIO = AudioContent.from("YXVkaW8=", "audio/mpeg");

    @Mock
    private ChatModel delegate;
    @Mock
    private BudgetManager budgetManager;
    @Captor
    private ArgumentCaptor<ChatRequest> requestCaptor;

    @BeforeEach
    void setUp() {
        lenient().when(delegate.chat(any(ChatRequest.class), any(ChatRequestOptions.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
    }

    private static List<ChatMessage> turn(int index) {
        var call = ToolExecutionRequest.builder().id("call-" + index).name("search").arguments("{\"query\": \"q%d\"}".formatted(index))
                .build();
        return List.of(AiMessage.from(List.of(call)), ToolExecutionResultMessage.from(call, "result %d ".formatted(index).repeat(200)));
    }

    private static List<ChatMessage> conversation(int turns) {
        var messages = new ArrayList<ChatMessage>(List.of(INSTRUCTIONS, TASK));
        for (int i = 0; i < turns; i++) {
            messages.addAll(turn(i));
        }
        return messages;
    }

    private static int tokensOf(List<ChatMessage> messages) {
        return messages.stream().mapToInt(BoundedChatModel::estimatedTokens).sum();
    }

    @Test
    void chat_shouldSendTheRequestUnchanged_whenItFitsTheWindow() {
        var request = ChatRequest.builder().messages(conversation(3)).build();

        new BoundedChatModel(delegate, budgetManager, () -> 1_000_000).chat(request, OPTIONS);

        verify(delegate).chat(requestCaptor.capture(), any(ChatRequestOptions.class));
        assertThat(requestCaptor.getValue()).isSameAs(request);
    }

    @Test
    void chat_shouldClearTheResultsOfAllButTheNewestSixToolCallsAndKeepEveryCall_whenThatIsEnoughToFitTheWindow() {
        var messages = conversation(8);
        var cleared = BoundedChatModelTest.clearedOldestResults(messages, 2);
        int window = (int) Math.ceil(tokensOf(cleared) / 0.9);

        new BoundedChatModel(delegate, budgetManager, () -> window).chat(ChatRequest.builder().messages(messages).build(), OPTIONS);

        verify(delegate).chat(requestCaptor.capture(), any(ChatRequestOptions.class));
        var sent = requestCaptor.getValue().messages();
        assertThat(sent).isEqualTo(cleared);
        assertThat(sent).hasSameSizeAs(messages);
        assertThat(sent).filteredOn(ToolExecutionResultMessage.class::isInstance)
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactly(BoundedChatModel.CLEARED_TOOL_RESULT, BoundedChatModel.CLEARED_TOOL_RESULT,
                        resultText(2), resultText(3), resultText(4), resultText(5), resultText(6), resultText(7));
    }

    @Test
    void chat_shouldDropTheOldestTurnsButKeepTheInstructionsAndTheTask_whenClearingTheToolResultsIsNotEnough() {
        var messages = conversation(4);
        int window = (int) Math.ceil((tokensOf(messages) - tokensOf(turn(0))) / 0.9);

        new BoundedChatModel(delegate, budgetManager, () -> window).chat(ChatRequest.builder().messages(messages).build(), OPTIONS);

        verify(delegate).chat(requestCaptor.capture(), any(ChatRequestOptions.class));
        var sent = requestCaptor.getValue().messages();
        assertThat(sent).hasSize(messages.size() - 2);
        assertThat(sent.subList(0, 2)).containsExactly(INSTRUCTIONS, TASK);
        assertThat(sent.subList(2, sent.size())).isEqualTo(messages.subList(4, messages.size()));
        assertThat(tokensOf(sent)).isLessThanOrEqualTo((int) (window * 0.9));
    }

    @Test
    void withinTokens_shouldKeepTheNewestTurn_whenEvenItAloneDoesNotFit() {
        var messages = conversation(3);

        var kept = BoundedChatModel.withinTokens(messages, 1);

        assertThat(kept).containsExactly(INSTRUCTIONS, TASK, messages.get(6), messages.get(7));
    }

    @Test
    void withinTokens_shouldKeepEveryMessage_whenThereIsNoModelTurnToDrop() {
        var messages = List.<ChatMessage>of(INSTRUCTIONS, TASK);

        assertThat(BoundedChatModel.withinTokens(messages, 1)).containsExactlyElementsOf(messages);
    }

    @Test
    void chat_shouldLookUpTheWindowEveryTimeFromTheGivenSource() {
        var lookups = new AtomicInteger();
        var model = new BoundedChatModel(delegate, budgetManager, () -> {
            lookups.incrementAndGet();
            return 1_000_000;
        });

        model.chat(ChatRequest.builder().messages(TASK).build(), OPTIONS);
        model.chat(ChatRequest.builder().messages(TASK).build(), OPTIONS);

        assertThat(lookups).hasValue(2);
    }

    private static String resultText(int index) {
        return "result %d ".formatted(index).repeat(200);
    }

    private static List<ChatMessage> clearedOldestResults(List<ChatMessage> messages, int count) {
        var cleared = new ArrayList<ChatMessage>();
        int toClear = count;
        for (var message : messages) {
            if (toClear > 0 && message instanceof ToolExecutionResultMessage result) {
                cleared.add(ToolExecutionResultMessage.from(result.id(), result.toolName(), BoundedChatModel.CLEARED_TOOL_RESULT));
                toClear--;
            } else {
                cleared.add(message);
            }
        }
        return cleared;
    }

    @Test
    void chat_shouldNotSendTheRequest_whenTheTaskReachedItsRequestLimit() {
        doThrow(new BudgetExceededException("Request limit exceeded")).when(budgetManager).checkRequestLimit();
        var model = new BoundedChatModel(delegate, budgetManager, () -> 1_000_000);

        assertThatThrownBy(() -> model.chat(ChatRequest.builder().messages(TASK).build(), OPTIONS))
                .isInstanceOf(BudgetExceededException.class);
        verify(delegate, never()).chat(any(ChatRequest.class), any(ChatRequestOptions.class));
    }

    @Test
    void chat_shouldNotSendTheRequest_whenTheTaskPassedItsToolCallLimit() {
        doThrow(new BudgetExceededException("Tool call limit exceeded")).when(budgetManager).checkAllBudgets();
        var model = new BoundedChatModel(delegate, budgetManager, () -> 1_000_000);

        assertThatThrownBy(() -> model.chat(ChatRequest.builder().messages(TASK).build(), OPTIONS))
                .isInstanceOf(BudgetExceededException.class);
        verify(delegate, never()).chat(any(ChatRequest.class), any(ChatRequestOptions.class));
    }

    @Test
    void chat_shouldLeaveOutVideoAndAudio_andSayItOnce_whenTheProviderTakesNeither() {
        when(delegate.provider()).thenReturn(ANTHROPIC);
        var image = ImageContent.from("aGVsbG8=", "image/png");
        var withMedia = UserMessage.from(List.of(TextContent.from("failed run"), VIDEO, image, AUDIO));
        var model = new BoundedChatModel(delegate, budgetManager, () -> 1_000_000);

        var firstLogs = loggedMessagesOf(BoundedChatModel.class,
                () -> model.chat(ChatRequest.builder().messages(INSTRUCTIONS, withMedia).build(), OPTIONS));
        var followUp = new ArrayList<ChatMessage>(List.of(INSTRUCTIONS, withMedia));
        followUp.addAll(turn(0));
        var laterLogs = loggedMessagesOf(BoundedChatModel.class,
                () -> model.chat(ChatRequest.builder().messages(followUp).build(), OPTIONS));

        verify(delegate, times(2)).chat(requestCaptor.capture(), any(ChatRequestOptions.class));
        for (var sent : requestCaptor.getAllValues()) {
            assertThat(((UserMessage) sent.messages().get(1)).contents()).containsExactly(TextContent.from("failed run"), image);
        }
        assertThat(requestCaptor.getAllValues().getLast().messages()).hasSize(4);
        assertThat(firstLogs).anyMatch(line -> line.contains("Leaving out the video and audio files") && line.contains("ANTHROPIC"));
        assertThat(laterLogs).noneMatch(line -> line.contains("Leaving out"));
    }

    @Test
    void chat_shouldPutANoteInPlaceOfTheMessage_whenItHadOnlyVideoAndAudio() {
        when(delegate.provider()).thenReturn(OPEN_AI);

        new BoundedChatModel(delegate, budgetManager, () -> 1_000_000)
                .chat(ChatRequest.builder().messages(INSTRUCTIONS, UserMessage.from(List.of(VIDEO, AUDIO))).build(), OPTIONS);

        verify(delegate).chat(requestCaptor.capture(), any(ChatRequestOptions.class));
        assertThat(((UserMessage) requestCaptor.getValue().messages().getLast()).contents())
                .containsExactly(TextContent.from(BoundedChatModel.LEFT_OUT_MEDIA));
    }

    @ParameterizedTest
    @EnumSource(value = ModelProvider.class, names = {"GOOGLE_AI_GEMINI", "GOOGLE_GENAI", "GOOGLE_VERTEX_AI_GEMINI"})
    void chat_shouldSendVideoAndAudio_whenTheProviderTakesThem(ModelProvider provider) {
        when(delegate.provider()).thenReturn(provider);
        var withMedia = UserMessage.from(List.of(TextContent.from("run"), VIDEO, AUDIO));
        var request = ChatRequest.builder().messages(INSTRUCTIONS, withMedia).build();

        new BoundedChatModel(delegate, budgetManager, () -> 1_000_000).chat(request, OPTIONS);

        verify(delegate).chat(requestCaptor.capture(), any(ChatRequestOptions.class));
        assertThat(requestCaptor.getValue()).isSameAs(request);
    }

    @Test
    void estimatedTokens_shouldCountAnImageAsAFullSizeImage() {
        var withImage = UserMessage.from(List.of(TextContent.from("look"), ImageContent.from("aGVsbG8=", "image/png")));

        assertThat(BoundedChatModel.estimatedTokens(withImage))
                .isEqualTo(BoundedChatModel.estimatedTokens(UserMessage.from("look")) + 1_600);
    }
}
