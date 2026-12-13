// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.agents;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionResult;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.core.agents.AgentServiceDefaults.AgentDescription;
import org.quaia.core.agents.AgentServiceDefaults.ToolCallRequiredGuardrail;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.tools.InheritanceAwareToolProvider;

import java.util.List;
import java.util.Map;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.agents.AgentServiceDefaults.subAgentBuilder;
import static org.quaia.core.agents.AgentServiceDefaults.withAgentDefaults;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

class AgentServiceDefaultsTest {
    private static final RetryPolicy RETRY_POLICY = new RetryPolicy(2, 0, 0);
    private static final String RESULT_TOOL = "endExecutionAndGetFinalResult";
    private static final String INTERRUPTION_TOOL = "interruptExecution";
    private static final String VALID_RESULT_ARGUMENTS = "{\"result\": {\"value\": \"done\"}}";

    @AfterEach
    void resetBudget() {
    }

    @Test
    void withAgentDefaults_shouldOfferTheInterruptionToolNextToTheResultTool_whenTheResultToolIsGivenAsAnObject() {
        var model = FakeChatModel.answering(toolCall(INTERRUPTION_TOOL, "{\"reason\": \"the form does not exist\"}"));
        var agent = agentWithResultObject(model);

        assertThatThrownBy(() -> agent.executeAndGetResult(() -> agent.run("go")))
                .isInstanceOf(AgentInterruptedException.class)
                .satisfies(e -> assertThat(((AgentInterruptedException) e).getReason()).isEqualTo("the form does not exist"));
        assertThat(model.requests().getFirst().toolSpecifications()).extracting(specification -> specification.name())
                .containsExactlyInAnyOrder(RESULT_TOOL, INTERRUPTION_TOOL);
    }

    @Test
    void withAgentDefaults_shouldAskAgainAndExtractTheResult_whenTheModelAnswersWithPlainText() {
        var model = FakeChatModel.answering(AiMessage.from("The task is done."), toolCall(RESULT_TOOL, VALID_RESULT_ARGUMENTS));
        var agent = agentWithResultObject(model);

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(lastUserText(model.requests().getLast())).contains("no tool call");
    }

    @Test
    void withAgentDefaults_shouldExtractTheResultAfterAReprompt_whenTheToolsComeFromAToolProvider() {
        var tools = new CountingTools();
        var model = FakeChatModel.answering(AiMessage.from("I will not call a tool."),
                toolCall("countCall", "{}"),
                toolCall(RESULT_TOOL, VALID_RESULT_ARGUMENTS));
        var agent = agentWithToolProvider(model, tools);

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(tools.calls).isEqualTo(1);
    }

    @Test
    void subAgentBuilder_shouldBuildTheAgentWithTheSharedSetupOnTheChatModel_withTheSystemPromptAndTheProvidersTools() {
        var tools = new CountingTools();
        var model = FakeChatModel.answering(AiMessage.from("I will not call a tool."),
                toolCall("countCall", "{}"),
                toolCall(RESULT_TOOL, VALID_RESULT_ARGUMENTS));
        var agent = subAgentBuilder(TestAgent.class, testAgentDescription(), new DefaultToolErrorHandler(RETRY_POLICY), model,
                "You count the calls.", new InheritanceAwareToolProvider<>(new BudgetManager(new AgentConfig()), List.of(tools),
                        TestResult.class))
                .build();

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(tools.calls).isEqualTo(1);
        assertThat(model.requests()).hasSize(3);
        assertThat(model.requests().getFirst().messages().getFirst()).isEqualTo(SystemMessage.from("You count the calls."));
        assertThat(model.requests().getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .contains("countCall", RESULT_TOOL, INTERRUPTION_TOOL);
    }

    @Test
    void withAgentDefaults_shouldPropagateAnInterruptionAfterAReprompt() {
        var model = FakeChatModel.answering(AiMessage.from("No."), toolCall(INTERRUPTION_TOOL, "{\"reason\": \"no access\"}"));
        var agent = agentWithToolProvider(model, new CountingTools());

        assertThatThrownBy(() -> agent.executeAndGetResult(() -> agent.run("go")))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("no access");
    }

    @Test
    void withAgentDefaults_shouldEndTheRunWithAnError_whenTheModelKeepsAnsweringWithPlainText() {
        var model = FakeChatModel.answering(AiMessage.from("one"), AiMessage.from("two"), AiMessage.from("three"), AiMessage.from("four"));
        var agent = agentWithResultObject(model);

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.getMessage()).contains("The model answered with plain text instead of calling a tool");
        assertThat(model.requests()).as("the first answer and three reprompts").hasSize(4);
    }

    @Test
    void withAgentDefaults_shouldStartTheRetriesOfAToolAfresh_whenTheToolSucceeds() {
        var tools = new FailingTwiceInARowTools();
        var model = FakeChatModel.answering(toolCall("flakyCall", "{}"), toolCall("flakyCall", "{}"), toolCall("flakyCall", "{}"),
                toolCall("flakyCall", "{}"), toolCall("flakyCall", "{}"), toolCall(RESULT_TOOL, VALID_RESULT_ARGUMENTS));
        var agent = agentWithToolProvider(model, tools);

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(tools.calls).as("two failures, a success and two more failures, each within the limit of two").isEqualTo(5);
    }

    @Test
    void withAgentDefaults_shouldEndTheRun_whenAToolFailsMoreOftenInARowThanItsRetriesAllow() {
        var tools = new FailingOnceTools();
        var model = FakeChatModel.answering(toolCall("failOnce", "{}"), toolCall("failOnce", "{}"), toolCall("failOnce", "{}"));
        var agent = agentWithToolProvider(model, tools);

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.getMessage()).contains("Retry policy exceeded because of max retries");
        assertThat(tools.calls).isEqualTo(3);
        assertThat(model.requests()).hasSize(3);
    }

    @Test
    void withAgentDefaults_shouldReturnInvalidToolArgumentsToTheModel() {
        var model = FakeChatModel.answering(toolCall(RESULT_TOOL, "{\"result\": \"not an object"), toolCall(RESULT_TOOL, VALID_RESULT_ARGUMENTS));
        var agent = agentWithResultObject(model);

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(lastToolResultText(model.requests().getLast())).contains("could not be parsed");
    }

    @Test
    void withAgentDefaults_shouldReturnAFailedToolCallToTheModelWithoutRunningItAgain() {
        var tools = new FailingOnceTools();
        var model = FakeChatModel.answering(toolCall("failOnce", "{}"), toolCall(RESULT_TOOL, VALID_RESULT_ARGUMENTS));
        var agent = agentWithToolProvider(model, tools);

        var result = agent.executeAndGetResult(() -> agent.run("go"));

        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(tools.calls).isEqualTo(1);
        assertThat(lastToolResultText(model.requests().getLast())).isEqualTo("The service is unavailable, the request may have been sent");
    }

    @Test
    void withAgentDefaults_shouldEndTheRunOfTheCallerWithoutARetry_whenThePromptGuardRejectsTheInputOfASubAgentRunInsideATool() {
        var rejection = new PromptGuardException("Prompt injection attack detected in the user prompt.");
        ChatModel rejectingModel = new ChatModel() {
            @Override
            public ChatResponse doChat(@NotNull ChatRequest chatRequest) {
                throw rejection;
            }
        };
        var tools = new DelegatingTools(agentWithResultObject(rejectingModel));
        var model = FakeChatModel.answering(toolCall("delegate", "{}"), toolCall("delegate", "{}"), toolCall(RESULT_TOOL, VALID_RESULT_ARGUMENTS));
        var agent = agentWithToolProvider(model, tools);

        assertThatThrownBy(() -> agent.executeWithRetry(() -> agent.run("go"), _ -> true, new RetryPolicy(3, 0, 1000)))
                .isSameAs(rejection);
        assertThat(tools.calls).isEqualTo(1);
        assertThat(model.requests()).as("the rejection never goes back to the model").hasSize(1);
    }

    @Test
    void withAgentDefaults_shouldLogTheAgentWithItsModelResultTypeMcpServerAndTools() {
        var agent = AgentDescription.of("Incident Creation Agent", "anthropic:claude-haiku-5-5", TestResult.class,
                "http://jira-mcp:9000/mcp", List.of(new CountingTools(), new FailingOnceTools()));

        var logged = loggedMessagesOf(AgentServiceDefaults.class,
                () -> withAgentDefaults(AiServices.builder(TestAgent.class), agent, new DefaultToolErrorHandler(RETRY_POLICY)));

        assertThat(logged).containsExactly("""
                Creating agent 'Incident Creation Agent' with the following configuration:
                - Model: anthropic:claude-haiku-5-5
                - Output Type: TestResult
                - MCP Server: http://jira-mcp:9000/mcp
                - Tools: [countCall, failOnce]""");
    }

    @Test
    void withAgentDefaults_shouldLogNoneAsTheMcpServer_whenTheAgentUsesNone() {
        var agent = new AgentDescription("item_selection", "gemini-3.8-flash", TestResult.class, null, List.of());

        var logged = loggedMessagesOf(AgentServiceDefaults.class,
                () -> withAgentDefaults(AiServices.builder(TestAgent.class), agent, new DefaultToolErrorHandler(RETRY_POLICY),
                        new TestResult("")));

        assertThat(logged).singleElement().asString().contains("- MCP Server: none", "- Tools: []");
    }

    private static TestAgent agentWithResultObject(ChatModel model) {
        return withAgentDefaults(AiServices.builder(TestAgent.class), testAgentDescription(), new DefaultToolErrorHandler(RETRY_POLICY),
                new TestResult(""))
                .chatModel(model)
                .build();
    }

    static AgentDescription testAgentDescription() {
        return new AgentDescription("test_agent", "test-model", TestResult.class, null, List.of());
    }

    private static TestAgent agentWithToolProvider(ChatModel model, Object tools) {
        return withAgentDefaults(AiServices.builder(TestAgent.class), testAgentDescription(), new DefaultToolErrorHandler(RETRY_POLICY))
                .chatModel(model)
                .toolProvider(new InheritanceAwareToolProvider<>(new BudgetManager(new AgentConfig()), List.of(tools), TestResult.class))
                .build();
    }

    private static AiMessage toolCall(String toolName, String arguments) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id(toolName + "-call").name(toolName).arguments(arguments).build()));
    }

    private static String lastUserText(ChatRequest request) {
        return request.messages().reversed().stream()
                .filter(UserMessage.class::isInstance)
                .map(message -> ((UserMessage) message).singleText())
                .findFirst()
                .orElseThrow();
    }

    private static String lastToolResultText(ChatRequest request) {
        ChatMessage last = request.messages().getLast();
        assertThat(last).isInstanceOf(ToolExecutionResultMessage.class);
        return ((ToolExecutionResultMessage) last).text();
    }

    // Public, because the AI service proxy can only invoke the default methods of a public interface.
    public interface TestAgent extends GenericAiAgent<TestResult> {
        Result<String> run(String input);

        @Override
        default String getAgentTaskDescription() {
            return "testing the shared agent setup";
        }
    }

    record TestResult(String value) implements FinalResult {
        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static TestResult endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) TestResult result) {
            return result;
        }
    }

    static class CountingTools {
        int calls;

        @Tool("Counts its calls")
        public String countCall() {
            calls++;
            return "counted";
        }
    }

    static class DelegatingTools {
        private final TestAgent subAgent;
        int calls;

        DelegatingTools(TestAgent subAgent) {
            this.subAgent = subAgent;
        }

        @Tool("Asks a sub-agent")
        public String delegate() {
            calls++;
            return subAgent.executeAndGetResult(() -> subAgent.run("check the page")).getMessage();
        }
    }

    static class FailingOnceTools {
        int calls;

        @Tool("Fails")
        public String failOnce() {
            calls++;
            throw new ToolExecutionException("The service is unavailable, the request may have been sent", TRANSIENT_TOOL_ERROR);
        }
    }

    static class FailingTwiceInARowTools {
        int calls;

        @Tool("Fails on all but every third call")
        public String flakyCall() {
            calls++;
            if (calls % 3 != 0) {
                throw new ToolExecutionException("The service did not answer", TRANSIENT_TOOL_ERROR);
            }
            return "answered";
        }
    }

    @Nested
    class ToolCallRequiredGuardrailTests {
        private final ToolCallRequiredGuardrail guardrail = new ToolCallRequiredGuardrail();
        private final InvocationContext invocationContext = InvocationContext.builder()
                .invocationParameters(new InvocationParameters())
                .build();

        @Test
        void validate_shouldRepromptTheModelToCallATool_whenTheAnswerHasNoToolCall() {
            var result = guardrail.validate(requestWith(AiMessage.from("Everything is fine.")));

            assertThat(result.isReprompt()).isTrue();
            assertThat(result.getReprompt()).hasValueSatisfying(reprompt -> assertThat(reprompt)
                    .contains("no tool call")
                    .contains("calling one of your tools"));
        }

        @Test
        void validate_shouldHandBackTheLastRecordedToolExecution_whenTheAnswerCallsATool() {
            var request = ToolExecutionRequest.builder().id("1").name("endExecutionAndGetFinalResult").arguments("{}").build();
            var execution = ToolExecution.builder()
                    .request(request)
                    .result(ToolExecutionResult.builder().result("the result").resultText("the result").build())
                    .invocationContext(invocationContext)
                    .build();
            ToolCallRequiredGuardrail.recordToolExecution(execution);

            var result = guardrail.validate(requestWith(AiMessage.from(List.of(request))));

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.<Result<String>>response(requestWith(AiMessage.from(List.of(request)))).toolExecutions())
                    .containsExactly(execution);
        }

        @Test
        void validate_shouldFail_whenTheAnswerCallsAToolButNoExecutionWasRecorded() {
            var request = ToolExecutionRequest.builder().id("1").name("endExecutionAndGetFinalResult").arguments("{}").build();

            var result = guardrail.validate(requestWith(AiMessage.from(List.of(request))));

            assertThat(result.isFatal()).isTrue();
        }

        private OutputGuardrailRequest requestWith(AiMessage aiMessage) {
            return OutputGuardrailRequest.builder()
                    .responseFromLLM(ChatResponse.builder().aiMessage(aiMessage).build())
                    .chatExecutor(mock(ChatExecutor.class))
                    .requestParams(GuardrailRequestParams.builder()
                            .invocationContext(invocationContext)
                            .userMessageTemplate("")
                            .variables(Map.of())
                            .build())
                    .build();
        }
    }
}
