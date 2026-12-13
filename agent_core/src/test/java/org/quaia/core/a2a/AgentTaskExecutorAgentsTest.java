// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.EmptyExecutionResult;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.mcp.AtlassianMcpTools;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;

class AgentTaskExecutorAgentsTest {
    private static final AgentTaskExecutor.AgentIdentity AGENT =
            new AgentTaskExecutor.AgentIdentity("Jira Requirements Reviewer", "1.8.1", "anthropic:claude-haiku-5-5", "http://jira-mcp/mcp");
    private static final ScriptedToolCall FINAL_RESULT = new ScriptedToolCall("endExecutionAndGetFinalResult",
            "{\"result\": {\"executionSuccess\": true, \"message\": \"done\"}}");

    private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
    private final AgentTaskExecutor<EmptyExecutionResult> executor = new AgentTaskExecutor<>(AGENT, EmptyExecutionResult.class,
            "review_requirements (lead)", AgentTaskExecutorTest.pricedConfig(new ModelPricing(Map.of())), mock(BudgetManager.class),
            mock(GenAiMetrics.class), AgentTaskExecutorTest.modelFactory(), TaskLogStream.FLUSH_INTERVAL) {
        @Override
        protected @NonNull EmptyExecutionResult run(@NonNull TaskRequest request) {
            return new EmptyExecutionResult(true, null);
        }
    };

    public interface StubAgent extends GenericAiAgent<EmptyExecutionResult> {
        Result<String> work(@UserMessage List<Content> input);

        @Override
        default String getAgentTaskDescription() {
            return "doing the stub work";
        }
    }

    @AfterEach
    void resetBudget() {
    }

    @Test
    void mainAgent_shouldOfferTheSetupsToolsTheResultToolAndTheMcpTools_underTheSetupsPrompt() {
        var mcpTools = mock(AtlassianMcpTools.class);
        var getIssue = ToolSpecification.builder().name("jira_get_issue").description("Reads a Jira issue").build();
        when(mcpTools.provideTools(any())).thenReturn(ToolProviderResult.builder().add(getIssue, (_, _) -> "{}").build());
        var setup = executor.mainAgentSetup(new TaskRequest("task-1", "Review PROJ-1", List.of(), List.of()), "Review the issue.");

        var agent = executor.mainAgent(StubAgent.class, EmptyExecutionResult.class, scriptedModel(), setup, mcpTools);
        var result = agent.executeAndGetResult(() -> agent.work(userMessageContents("Review PROJ-1"))).resultOrThrow("no result");

        assertThat(result).isEqualTo(new EmptyExecutionResult(true, "done"));
        assertThat(requests.getFirst().toolSpecifications()).extracting(ToolSpecification::name).containsExactlyInAnyOrder("reportActivity",
                "jira_get_issue", "endExecutionAndGetFinalResult", "interruptExecution");
        assertThat(((SystemMessage) requests.getFirst().messages().getFirst()).text()).isEqualTo(setup.systemPrompt());
    }

    @Test
    void mainAgent_shouldOfferOnlyTheSetupsToolsAndTheResultTool_whenItHasNoMcpTools() {
        var setup = executor.mainAgentSetup(new TaskRequest("task-1", "Design PROJ-1", List.of(), List.of()), "Design the test cases.");

        var agent = executor.mainAgent(StubAgent.class, EmptyExecutionResult.class, scriptedModel(), setup, null, List.of());
        var result = agent.executeAndGetResult(() -> agent.work(userMessageContents("Design PROJ-1"))).resultOrThrow("no result");

        assertThat(result).isEqualTo(new EmptyExecutionResult(true, "done"));
        assertThat(requests.getFirst().toolSpecifications()).extracting(ToolSpecification::name).containsExactlyInAnyOrder("reportActivity",
                "endExecutionAndGetFinalResult", "interruptExecution");
    }

    @Test
    void mainAgent_shouldReturnItsResultThroughItsResultTools_andSendARejectedResultBackToTheModel() {
        var mcpTools = mock(AtlassianMcpTools.class);
        when(mcpTools.provideTools(any())).thenReturn(ToolProviderResult.builder().build());
        var rejectedFirst = toolCall("returnCheckedResult", Map.of("result", Map.of("executionSuccess", true, "message", "draft")));
        var acceptedNext = toolCall("returnCheckedResult", Map.of("result", Map.of("executionSuccess", true, "message", "checked")));
        var model = new FakeChatModel((_, round, _) -> round == 0 ? rejectedFirst : acceptedNext, List.of(recorder()));
        var setup = executor.mainAgentSetup(new TaskRequest("task-1", "Review PROJ-1", List.of(), List.of()), "Review the issue.");

        var agent = executor.mainAgent(StubAgent.class, EmptyExecutionResult.class, model, setup, mcpTools,
                List.of(new CheckedResultTool()));
        var result = agent.executeAndGetResult(() -> agent.work(userMessageContents("Review PROJ-1"))).resultOrThrow("no result");

        assertThat(result).isEqualTo(new EmptyExecutionResult(true, "checked"));
        assertThat(requests).hasSize(2);
        assertThat(requests.getFirst().toolSpecifications()).extracting(ToolSpecification::name).containsExactlyInAnyOrder("reportActivity",
                "returnCheckedResult", "endExecutionAndGetFinalResult", "interruptExecution");
    }

    @Test
    void runMainAgent_shouldOfferTheInterruptionTool_unlessTheRunLeavesItOut_andSendACallOfAMissingToolBackToTheModel() {
        var interruption = toolCall("interruptExecution", Map.of("reason", "Good enough."));
        var model = new FakeChatModel((_, round, _) -> round == 0 ? interruption : FINAL_RESULT, List.of(recorder()));
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(new GenAiModel(model));
        var mainExecutor = new AgentTaskExecutor<>(AGENT, EmptyExecutionResult.class, "design (lead)",
                AgentTaskExecutorTest.pricedConfig(new ModelPricing(Map.of())), mock(BudgetManager.class), mock(GenAiMetrics.class),
                modelFactory, TaskLogStream.FLUSH_INTERVAL) {
            @Override
            protected @NonNull EmptyExecutionResult run(@NonNull TaskRequest request) {
                return runMainAgent(request, new MainAgentRun<StubAgent>(StubAgent.class, "Design.", List.of(), List.of(), Set.of(),
                        agent -> agent.work(userMessageContents(request.text())), "no result", false));
            }
        };

        var result = mainExecutor.run(new TaskRequest("task-1", "Design PROJ-1", List.of(), List.of()));

        assertThat(result).isEqualTo(new EmptyExecutionResult(true, "done"));
        assertThat(requests.getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("reportActivity", "endExecutionAndGetFinalResult");
        assertThat(((ToolExecutionResultMessage) requests.getLast().messages().getLast()).text())
                .isEqualTo("There is no tool named 'interruptExecution'; call one of the tools you have.");
        var offering = new AgentTaskExecutor.MainAgentRun<StubAgent>(StubAgent.class, "Review.", List.of(), List.of(), Set.of(),
                _ -> null, "no result");
        assertThat(offering.offersInterruption()).isTrue();
    }

    @Test
    void subAgent_shouldOfferOnlyItsResultToolAndTheInterruption_underItsPrompt() {
        var agent = executor.subAgent(StubAgent.class, "merge_reviews", EmptyExecutionResult.class, scriptedModel(), "Merge the reviews.");
        var result = agent.executeAndGetResult(() -> agent.work(userMessageContents("Review A"))).resultOrThrow("no result");

        assertThat(result).isEqualTo(new EmptyExecutionResult(true, "done"));
        assertThat(requests.getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("endExecutionAndGetFinalResult", "interruptExecution");
        assertThat(((SystemMessage) requests.getFirst().messages().getFirst()).text()).isEqualTo("Merge the reviews.");
    }

    @Test
    void subAgent_shouldOfferItsOwnToolsAndResultTools_andSendARejectedResultBackToTheModel() {
        var rejectedFirst = toolCall("returnCheckedResult", Map.of("result", Map.of("executionSuccess", true, "message", "draft")));
        var acceptedNext = toolCall("returnCheckedResult", Map.of("result", Map.of("executionSuccess", true, "message", "checked")));
        var priorResults = new CopyOnWriteArrayList<String>();
        var model = new FakeChatModel((_, round, results) -> {
            results.forEach(result -> priorResults.add(result.text()));
            return round == 0 ? rejectedFirst : acceptedNext;
        }, List.of(recorder()));

        var agent = executor.subAgent(StubAgent.class, "fix_test_case", EmptyExecutionResult.class, model, "Fix the test case.",
                List.of(new LookUpTools()), List.of(new CheckedResultTool()));
        var result = agent.executeAndGetResult(() -> agent.work(userMessageContents("Fix TC-1"))).resultOrThrow("no result");

        assertThat(result).isEqualTo(new EmptyExecutionResult(true, "checked"));
        assertThat(requests.getFirst().toolSpecifications()).extracting(ToolSpecification::name).containsExactlyInAnyOrder("lookUp",
                "returnCheckedResult", "endExecutionAndGetFinalResult", "interruptExecution");
        assertThat(priorResults).singleElement().asString().contains("Only a checked result is accepted");
        assertThat(((SystemMessage) requests.getFirst().messages().getFirst()).text()).isEqualTo("Fix the test case.");
    }

    public static final class LookUpTools {
        @Tool("Looks a value up")
        public String lookUp(@P("The key to look up") String key) {
            return key;
        }
    }

    public static final class CheckedResultTool {
        @Tool(value = "Returns the checked result", returnBehavior = IMMEDIATE_IF_LAST)
        public EmptyExecutionResult returnCheckedResult(@P("The result") EmptyExecutionResult result) {
            if (!"checked".equals(result.message())) {
                throw new ToolExecutionException("Only a checked result is accepted", TRANSIENT_TOOL_ERROR);
            }
            return result;
        }
    }

    private ChatModelListener recorder() {
        return new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext context) {
                requests.add(context.chatRequest());
            }
        };
    }

    private FakeChatModel scriptedModel() {
        return new FakeChatModel((_, _, _) -> FINAL_RESULT, List.of(recorder()));
    }
}
