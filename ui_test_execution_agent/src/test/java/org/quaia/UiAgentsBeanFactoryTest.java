// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.config.BudgetSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.tools.TestContextDataTools;
import org.quaia.agents.UiElementExtendedDescriptionAgent.UiElementDescription;
import org.quaia.agents.UiElementExtendedDescriptionAgent.UiElementIdentificationResult;
import org.quaia.tools.CommonTools;
import org.quaia.tools.ElementLocatorTools;
import org.quaia.tools.KeyboardTools;
import org.quaia.tools.MouseTools;
import org.quaia.tools.SpinnerTools;
import org.quaia.tools.UiElementDbTools;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

class UiAgentsBeanFactoryTest {

    @Test
    void resolveMaxToolCallingRoundTrips_shouldReturnConfiguredBudget_whenFullyUnattended() {
        var config = spiedConfig();
        when(config.isFullyUnattended()).thenReturn(true);
        when(config.budgets()).thenReturn(new BudgetSettings(0, 10, 0, OptionalInt.empty(), OptionalInt.empty()));
        var factory = new UiAgentsBeanFactory(mock(ModelFactory.class), config, new BudgetManager(config));

        assertThat(factory.resolveMaxToolCallingRoundTrips()).isEqualTo(10);
    }

    @Test
    void resolveMaxToolCallingRoundTrips_shouldReturnLangChain4jDefault_whenSupervised() {
        var config = spiedConfig();
        when(config.isFullyUnattended()).thenReturn(false);
        var factory = new UiAgentsBeanFactory(mock(ModelFactory.class), config, new BudgetManager(config));

        assertThat(factory.resolveMaxToolCallingRoundTrips()).isEqualTo(100);
    }

    @Test
    void beanMethods_shouldBuildAgents_withResolvedRoundTripLimit() {
        var config = spiedConfig();
        when(config.isFullyUnattended()).thenReturn(false);
        when(config.getActionRetryPolicy()).thenReturn(mock(RetryPolicy.class));
        when(config.getVerificationRetryPolicy()).thenReturn(mock(RetryPolicy.class));
        when(config.getKnowledgeCollectionElementResolutionAgentPromptVersion()).thenReturn("v1.0.0");
        when(config.getUiStateCheckAgentPromptVersion()).thenReturn("v1.0.0");
        when(config.getTestStepVerificationAgentPromptVersion()).thenReturn("v1.0.0");
        when(config.getPreconditionVerificationAgentPromptVersion()).thenReturn("v1.0.0");
        when(config.getTestStepActionAgentPromptVersion()).thenReturn("v1.0.0");
        when(config.getPreconditionAgentPromptVersion()).thenReturn("v1.0.0");
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(any(), any(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        var factory = new UiAgentsBeanFactory(modelFactory, config, new BudgetManager(config));

        assertThat(factory.getKnowledgeCollectionElementResolutionAgent(
                mock(ElementLocatorTools.class), mock(UiElementDbTools.class), mock(SpinnerTools.class))).isNotNull();
        assertThat(factory.getUiStateCheckAgent()).isNotNull();
        assertThat(factory.getTestStepVerificationAgent()).isNotNull();
        assertThat(factory.getPreconditionVerificationAgent()).isNotNull();
        assertThat(factory.getUiTestStepActionAgent(
                mock(CommonTools.class), mock(MouseTools.class), mock(KeyboardTools.class),
                mock(ElementLocatorTools.class), mock(TestContextDataTools.class))).isNotNull();
        assertThat(factory.getPreconditionActionAgent(
                mock(CommonTools.class), mock(MouseTools.class), mock(KeyboardTools.class),
                mock(ElementLocatorTools.class), mock(TestContextDataTools.class))).isNotNull();
    }

    @Test
    void beanMethods_shouldBuildAgentsThatOfferTheInterruptionToolOnceAndEndTheirRunWithIt() {
        var config = spiedConfig();
        when(config.getActionRetryPolicy()).thenReturn(new RetryPolicy(2, 0, 10_000));
        when(config.getTestStepActionAgentPromptVersion()).thenReturn("v1.0.0");
        when(config.getDbElementCandidateSelectionAgentPromptVersion()).thenReturn("v1.0.0");
        var offeredToolNames = new ArrayList<List<String>>();
        ChatModel interruptingModel = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                offeredToolNames.add(request.toolSpecifications().stream().map(ToolSpecification::name).toList());
                return ChatResponse.builder().aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder().id("1")
                        .name("interruptExecution").arguments("{\"reason\": \"the screen is locked\"}").build()))).build();
            }
        };
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(any(), any(), any())).thenReturn(new GenAiModel(interruptingModel));
        var factory = new UiAgentsBeanFactory(modelFactory, config, new BudgetManager(config));
        var screenshot = ImageContent.from("aW1hZ2U=", "image/png");
        var actionAgent = factory.getUiTestStepActionAgent(mock(CommonTools.class), mock(MouseTools.class), mock(KeyboardTools.class),
                mock(ElementLocatorTools.class), mock(TestContextDataTools.class));
        var selectionAgent = factory.getDbUiElementSelectionAgent();

        assertThatThrownBy(() -> actionAgent.executeAndGetResult(() -> actionAgent.execute(List.of(TextContent.from("Click OK")), screenshot)))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("the screen is locked");
        assertThatThrownBy(() -> selectionAgent.executeAndGetResult(
                () -> selectionAgent.selectBestElementFromCandidates(List.of(TextContent.from("OK button")), screenshot)))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("the screen is locked");
        assertThat(offeredToolNames).as("a provider-based and a result-object-based agent").hasSize(2)
                .allSatisfy(toolNames -> assertThat(toolNames).containsOnlyOnce("interruptExecution"));
    }

    @Test
    void uiElementExtendedDescriptionAgent_shouldFeedMalformedResultArgumentsBackToTheModel() {
        var config = spiedConfig();
        when(config.getActionRetryPolicy()).thenReturn(new RetryPolicy(2, 0, 10_000));
        when(config.getUiElementDescriptionMatcherAgentPromptVersion()).thenReturn("v1.0.0");
        var feedbackSentToModel = new AtomicReference<String>();
        ChatModel scriptedModel = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                if (request.messages().getLast() instanceof ToolExecutionResultMessage feedback) {
                    feedbackSentToModel.set(feedback.text());
                    return finalResultCall(VALID_RESULT_ARGUMENTS);
                }
                return finalResultCall(MALFORMED_RESULT_ARGUMENTS);
            }
        };
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(any(), any(), any())).thenReturn(new GenAiModel(scriptedModel));
        var agent = new UiAgentsBeanFactory(modelFactory, config, new BudgetManager(config)).getUiElementExtendedDescriptionAgent();

        var result = agent.executeAndGetResult(() -> agent.describeUiElement(List.of(TextContent.from("temperature cell")),
                ImageContent.from("aW1hZ2U=", "image/png")));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResultPayload()).isEqualTo(new UiElementIdentificationResult(true, false,
                new UiElementDescription("temperature cell", "Yellow cell", "Cellar row", "Status history panel", true)));
        assertThat(feedbackSentToModel.get()).startsWith("The arguments of this tool call could not be parsed: Unexpected end-of-input");
    }

    @Test
    void uiElementExtendedDescriptionAgent_shouldSendTheUserMessageVerbatimBeforeTheScreenshot_whenItContainsTemplatePlaceholders() {
        var config = spiedConfig();
        when(config.getActionRetryPolicy()).thenReturn(new RetryPolicy(2, 0, 10_000));
        when(config.getUiElementDescriptionMatcherAgentPromptVersion()).thenReturn("v1.0.0");
        var userMessageSentToModel = new AtomicReference<UserMessage>();
        ChatModel scriptedModel = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                request.messages().stream().filter(UserMessage.class::isInstance).map(UserMessage.class::cast).findFirst()
                        .ifPresent(userMessageSentToModel::set);
                return finalResultCall(VALID_RESULT_ARGUMENTS);
            }
        };
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(any(), any(), any())).thenReturn(new GenAiModel(scriptedModel));
        var agent = new UiAgentsBeanFactory(modelFactory, config, new BudgetManager(config)).getUiElementExtendedDescriptionAgent();
        var text = TextContent.from("## Relevant data context\nRoom = {{room}}, password = {{secret:password}}");
        var screenshot = ImageContent.from("aW1hZ2U=", "image/png");

        var result = agent.executeAndGetResult(() -> agent.describeUiElement(List.of(text), screenshot));

        assertThat(result.isSuccess()).isTrue();
        assertThat(userMessageSentToModel.get().contents()).containsExactly(text, screenshot);
    }

    // What a self-hosted model sent through a vLLM tool parser: the result object as a string, wrapped once more and missing a brace.
    private static final String MALFORMED_RESULT_ARGUMENTS = """
            {"result": "{\\"result\\": {\\"targetElementIdentified\\": true, \\"multipleElementsIdentified\\": false, \
            \\"elementDescription\\": {\\"name\\": \\"temperature cell\\", \\"ownDescription\\": \\"Yellow cell\\", \
            \\"locationDescription\\": \\"Cellar row\\", \\"parentSummary\\": \\"Status history panel\\", \
            \\"elementIsDataDependent\\": true}}"}""";
    private static final String VALID_RESULT_ARGUMENTS = """
            {"result": {"targetElementIdentified": true, "multipleElementsIdentified": false, "elementDescription": \
            {"name": "temperature cell", "ownDescription": "Yellow cell", "locationDescription": "Cellar row", \
            "parentSummary": "Status history panel", "elementIsDataDependent": true}}}""";

    private static UiTestAgentConfig spiedConfig() {
        return spy(new UiTestAgentConfig(environment(Map.of())));
    }

    private static ChatResponse finalResultCall(String arguments) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(ToolExecutionRequest.builder()
                        .id("call")
                        .name("endExecutionAndGetFinalResult")
                        .arguments(arguments)
                        .build()))
                .build();
    }
}
