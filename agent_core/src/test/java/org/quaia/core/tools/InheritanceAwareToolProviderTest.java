// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.agents.GenericAiAgent.ExecutionInterruption;
import org.quaia.core.dto.EmptyExecutionResult;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.telemetry.TokenUsageRecord;

import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static dev.langchain4j.agent.tool.ReturnBehavior.TO_LLM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.quaia.core.TestAgentConfigs.withEnvironment;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.plainText;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;

class InheritanceAwareToolProviderTest {
    private static final String INTERRUPTION_TOOL_NAME = "interruptExecution";
    private static final String FINAL_RESULT_TOOL = "endExecutionAndGetFinalResult";
    private final BudgetManager budgetManager = new BudgetManager(new AgentConfig());

    @AfterEach
    void resetBudget() {
        budgetManager.reset();
    }

    @Test
    void constructor_shouldThrowOnNullResultClass() {
        assertThatThrownBy(() -> new InheritanceAwareToolProvider<>(budgetManager, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("resultClass must not be null");

        assertThatThrownBy(() -> new InheritanceAwareToolProvider<>(budgetManager, List.of(new BaseTool()), null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("resultClass must not be null");
    }

    @Test
    void provideTools_shouldFindToolsInObjectAndResultClass() {
        InheritanceAwareToolProvider<DummyResult> provider = new InheritanceAwareToolProvider<>(budgetManager, 
                List.of(new ChildTool()), DummyResult.class);

        ToolProviderRequest request = mock(ToolProviderRequest.class);
        ToolProviderResult result = provider.provideTools(request);

        assertThat(result.tools()).hasSize(4);
        assertThat(result.tools().keySet()).extracting(dev.langchain4j.agent.tool.ToolSpecification::name)
                .containsExactlyInAnyOrder("baseMethod", "childMethod", "resultMethod", INTERRUPTION_TOOL_NAME);
        assertThat(result.aiServiceTools()).extracting(AiServiceTool::name, AiServiceTool::returnBehavior)
                .containsExactlyInAnyOrder(tuple("baseMethod", TO_LLM), tuple("childMethod", TO_LLM),
                        tuple("resultMethod", IMMEDIATE_IF_LAST), tuple(INTERRUPTION_TOOL_NAME, IMMEDIATE_IF_LAST));
    }

    @Test
    void toolNames_shouldNameTheToolsOfEveryObject_inheritedOnesIncluded() {
        assertThat(InheritanceAwareToolProvider.toolNames(List.of(new ChildTool(), new CountingChildTool())))
                .containsExactlyInAnyOrder("baseMethod", "childMethod", "childMethod");
    }

    @Test
    void toolNames_shouldBeEmpty_whenThereAreNoToolObjects() {
        assertThat(InheritanceAwareToolProvider.toolNames(List.of())).isEmpty();
    }

    @Test
    void provideTools_shouldDescribeTheInterruptionToolAsTheWayToEndARunWithoutAResult() {
        ToolProviderResult result = new InheritanceAwareToolProvider<>(budgetManager, DummyResult.class)
                .provideTools(mock(ToolProviderRequest.class));

        var interruptionTool = result.tools().keySet().stream()
                .filter(specification -> specification.name().equals(INTERRUPTION_TOOL_NAME))
                .findFirst()
                .orElseThrow();
        assertThat(interruptionTool.description()).isEqualTo("Interrupts the execution immediately without producing any result.");
        assertThat(interruptionTool.parameters().properties()).containsOnlyKeys("reason");
        assertThat(interruptionTool.parameters().required()).containsExactly("reason");
    }

    @Test
    void provideTools_shouldLeaveOutTheInterruptionTool_whenBuiltWithoutIt() {
        ToolProviderResult result = new InheritanceAwareToolProvider<>(budgetManager, List.of(new BaseTool()), List.of(), DummyResult.class,
                false).provideTools(mock(ToolProviderRequest.class));

        assertThat(result.tools().keySet()).extracting(specification -> specification.name()).isNotEmpty()
                .doesNotContain(INTERRUPTION_TOOL_NAME);
    }

    @Test
    void provideTools_shouldEndTheRunWithTheInterruption_whenTheModelCallsTheInterruptionTool() {
        var agent = AiServices.builder(ResultAgent.class)
                .chatModel(interruptingModel())
                .toolProvider(new InheritanceAwareToolProvider<>(budgetManager, List.of(new ChildTool()), EmptyExecutionResult.class))
                .build();

        Result<String> result = agent.run("act");

        assertThat(result.toolExecutions().getLast().resultObject()).isEqualTo(new ExecutionInterruption("the page does not exist"));
    }

    @Test
    void provideTools_shouldWorkWithNoToolObjects() {
        InheritanceAwareToolProvider<DummyResult> provider = new InheritanceAwareToolProvider<>(budgetManager, DummyResult.class);

        ToolProviderRequest request = mock(ToolProviderRequest.class);
        ToolProviderResult result = provider.provideTools(request);

        assertThat(result.tools()).hasSize(2);
        assertThat(result.tools().keySet()).extracting(dev.langchain4j.agent.tool.ToolSpecification::name)
                .containsExactlyInAnyOrder("resultMethod", INTERRUPTION_TOOL_NAME);
        assertThat(result.aiServiceTools()).extracting(AiServiceTool::returnBehavior).containsOnly(IMMEDIATE_IF_LAST);
    }

    @Test
    void provideTools_shouldEndLoopWithoutAnotherModelTurn_whenBatchEndsWithFinalResultTool() {
        var model = singleBatchModel();
        var agent = AiServices.builder(ResultAgent.class)
                .chatModel(model)
                .toolProvider(new InheritanceAwareToolProvider<>(budgetManager, List.of(new ChildTool()), EmptyExecutionResult.class))
                .build();

        Result<String> result = agent.run("act");

        assertThat(model.requests().size()).isEqualTo(1);
        assertThat(result.toolExecutions()).extracting(execution -> execution.request().name())
                .containsExactly("childMethod", "endExecutionAndGetFinalResult");
        assertThat(result.toolExecutions().getLast().resultObject()).isEqualTo(new EmptyExecutionResult(true, "done"));
    }

    @Test
    void provideTools_shouldStopTheInvocationBeforeTheTool_whenTheTokenBudgetIsExhaustedMidInvocation() {
        budgetManager.consumeTokens(new TokenUsageRecord("execute_test_step", "openai", "gpt-test", "gpt-test",
                "gpt-test", null, 1,
                2_000_000, 0, 0, 0, 0, 0));
        var tool = new CountingChildTool();
        var agent = AiServices.builder(ResultAgent.class)
                .chatModel(singleBatchModel())
                .toolProvider(new InheritanceAwareToolProvider<>(budgetManager, List.of(tool), EmptyExecutionResult.class))
                .toolExecutionErrorHandler(new DefaultToolErrorHandler(new RetryPolicy(1, 0, 1000)))
                .build();

        assertThatThrownBy(() -> agent.run("act"))
                .isInstanceOf(BudgetExceededException.class)
                .hasMessageStartingWith("Token budget exceeded");
        assertThat(tool.calls).isZero();
    }

    @Test
    void provideTools_shouldStopTheInvocationBeforeTheTool_whenTheModelsOfTheTaskAskedForMoreToolCallsThanItsLimit() {
        var config = withEnvironment(Map.of("AGENT_TOOL_CALLS_LIMIT_PER_TASK", "1"));
        var limitedBudget = new BudgetManager(config);
        try {
            limitedBudget.consumeTokens(new TokenUsageRecord("main", "anthropic", "claude", "claude", "claude", null, 1, 10, 1, 0, 0,
                    2, 0));
            var tool = new CountingChildTool();
            var agent = AiServices.builder(ResultAgent.class)
                    .chatModel(singleBatchModel())
                    .toolProvider(new InheritanceAwareToolProvider<>(limitedBudget, List.of(tool), EmptyExecutionResult.class))
                    .toolExecutionErrorHandler(new DefaultToolErrorHandler(new RetryPolicy(1, 0, 1000)))
                    .build();

            assertThatThrownBy(() -> agent.run("act"))
                    .isInstanceOf(BudgetExceededException.class)
                    .hasMessage("Tool call limit exceeded: 2 > 1");
            assertThat(tool.calls).isZero();
        } finally {
            limitedBudget.reset();
        }
    }

    @Test
    void provideTools_shouldLeaveTheCallsOfTheResultToolsOutOfTheTaskToolCallLimit_butCountTheOtherTools() {
        var config = withEnvironment(Map.of("AGENT_TOOL_CALLS_LIMIT_PER_TASK", "1"));
        var limitedBudget = new BudgetManager(config);
        try {
            var toolProvider = new InheritanceAwareToolProvider<>(limitedBudget, List.of(), List.of(new InstanceResultTool()),
                    ResultWithoutTools.class);
            var finalResultAgent = AiServices.builder(ResultAgent.class)
                    .chatModel(finalResultOnlyModel())
                    .toolProvider(toolProvider)
                    .toolExecutionErrorHandler(new DefaultToolErrorHandler(new RetryPolicy(1, 0, 1000)))
                    .build();
            finalResultAgent.run("return");
            finalResultAgent.run("return");
            limitedBudget.consumeTokens(new TokenUsageRecord("main", "anthropic", "claude", "claude", "claude", null, 2, 10, 1, 0, 0,
                    3, 0));

            assertThatCode(limitedBudget::checkToolCallLimit).doesNotThrowAnyException();

            limitedBudget.consumeTokens(new TokenUsageRecord("main", "anthropic", "claude", "claude", "claude", null, 1, 10, 1, 0, 0,
                    1, 0));
            assertThatThrownBy(limitedBudget::checkToolCallLimit).hasMessage("Tool call limit exceeded: 2 > 1");
        } finally {
            limitedBudget.reset();
        }
    }

    @Test
    void provideTools_shouldKeepTheFinalResult_whenTheTokenBudgetIsExhaustedBeforeTheFinalResultTool() {
        budgetManager.consumeTokens(new TokenUsageRecord("execute_test_step", "openai", "gpt-test", "gpt-test",
                "gpt-test", null, 1,
                2_000_000, 0, 0, 0, 0, 0));
        var agent = AiServices.builder(ResultAgent.class)
                .chatModel(finalResultOnlyModel())
                .toolProvider(new InheritanceAwareToolProvider<>(budgetManager, List.of(new CountingChildTool()),
                        EmptyExecutionResult.class))
                .toolExecutionErrorHandler(new DefaultToolErrorHandler(new RetryPolicy(1, 0, 1000)))
                .build();

        Result<String> result = agent.run("act");

        assertThat(result.toolExecutions()).singleElement()
                .satisfies(execution -> assertThat(execution.resultObject()).isEqualTo(new EmptyExecutionResult(true, "done")));
    }

    @Test
    void provideTools_shouldKeepTheResultOfAnInstanceResultTool_whenTheTokenBudgetIsExhaustedBeforeIt() {
        budgetManager.consumeTokens(new TokenUsageRecord("execute_test_step", "openai", "gpt-test", "gpt-test",
                "gpt-test", null, 1,
                2_000_000, 0, 0, 0, 0, 0));
        var agent = AiServices.builder(ResultAgent.class)
                .chatModel(finalResultOnlyModel())
                .toolProvider(new InheritanceAwareToolProvider<>(budgetManager, List.of(new CountingChildTool()),
                        List.of(new InstanceResultTool()),
                        ResultWithoutTools.class))
                .toolExecutionErrorHandler(new DefaultToolErrorHandler(new RetryPolicy(1, 0, 1000)))
                .build();

        Result<String> result = agent.run("act");

        assertThat(result.toolExecutions()).singleElement()
                .satisfies(execution -> assertThat(execution.resultObject()).isEqualTo(new EmptyExecutionResult(true, "done")));
    }

    interface ResultAgent {
        Result<String> run(String input);
    }

    static final class ResultWithoutTools implements FinalResult {
    }

    static class InstanceResultTool {
        @Tool(value = "Result method", returnBehavior = IMMEDIATE_IF_LAST)
        public EmptyExecutionResult endExecutionAndGetFinalResult(EmptyExecutionResult result) {
            return result;
        }
    }

    static class CountingChildTool {
        int calls;

        @Tool("Child method")
        public void childMethod() {
            calls++;
        }
    }

    private static FakeChatModel singleBatchModel() {
        var actionThenEnd = toolCall("childMethod", Map.of()).batchedWith(new ScriptedToolCall(FINAL_RESULT_TOOL, "{\"result\": {\"executionSuccess\": true, \"message\": \"done\"}}"));
        return new FakeChatModel((_, round, _) -> round == 0 ? actionThenEnd : plainText("wrap-up turn"));
    }

    private static FakeChatModel interruptingModel() {
        return new FakeChatModel((_, _, _) -> new ScriptedToolCall(INTERRUPTION_TOOL_NAME, "{\"reason\": \"the page does not exist\"}"));
    }

    private static FakeChatModel finalResultOnlyModel() {
        return new FakeChatModel((_, _, _) -> new ScriptedToolCall(FINAL_RESULT_TOOL, "{\"result\": {\"executionSuccess\": true, \"message\": \"done\"}}"));
    }

    static class BaseTool {
        @Tool("Base method")
        public void baseMethod() {
        }

        public void notAToolBase() {
        }
    }

    static class ChildTool extends BaseTool {
        @Tool("Child method")
        public void childMethod() {
        }

        public void notAToolChild() {
        }
    }

    static class DummyResult implements FinalResult {
        @Tool(value = "Result method", returnBehavior = IMMEDIATE_IF_LAST)
        public void resultMethod() {
        }
    }
}
