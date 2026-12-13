// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quaia.core.a2a.TaskTokenUsage;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.dto.EmptyExecutionResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.telemetry.TokenUsageRecord;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.withEnvironment;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;

class SubAgentsTest {
    private static final ScriptedToolCall FINAL_RESULT = new ScriptedToolCall("endExecutionAndGetFinalResult",
            "{\"result\": {\"executionSuccess\": true, \"message\": \"done\"}}");

    private final BudgetManager budgetManager = new BudgetManager(withEnvironment(Map.of()));
    private final SubAgents subAgents = new SubAgents(budgetManager, "anthropic:claude-haiku-5-5", new RetryPolicy(2, 0, 0));
    private final TaskTokenUsage usage = mock(TaskTokenUsage.class);
    private final List<TokenUsageRecord> released = List.of();

    public interface StubAgent extends GenericAiAgent<EmptyExecutionResult> {
        Result<String> work(@UserMessage List<Content> input);

        @Override
        default String getAgentTaskDescription() {
            return "merging the reviews";
        }
    }

    @Test
    void runAsTask_shouldRunTheCallAsATaskOfItsOwn_releaseItsUsage_andLogItsSummary() {
        var runIds = ArgumentCaptor.forClass(String.class);
        when(usage.release(runIds.capture())).thenReturn(released);
        var agent = agentAnswering(FINAL_RESULT);

        var outcome = subAgents.runAsTask(usage, agent, () -> agent.work(userMessageContents("Merge A and B")));

        assertThat(outcome.resultOrThrow("no result")).isEqualTo(new EmptyExecutionResult(true, "done"));
        assertThat(runIds.getValue()).startsWith("sub-agent-run-");
        verify(usage).logSummary(released);
    }

    @Test
    void runAsTask_shouldLogTheSummaryAndPassTheInterruptionOn_whenTheModelInterruptsTheRun() {
        when(usage.release(any())).thenReturn(released);
        var agent = agentAnswering(toolCall("interruptExecution", Map.of("reason", "Nothing to merge.")));

        assertThatThrownBy(() -> subAgents.runAsTask(usage, agent, () -> agent.work(userMessageContents("Merge"))))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("Nothing to merge.");
        verify(usage).logSummary(released);
    }

    @Test
    void runAsTask_shouldReleaseTheUsageButLogNoSummary_whenTheRunFails() {
        when(usage.release(any())).thenReturn(released);
        var model = new FakeChatModel((_, _, _) -> {
            throw new IllegalArgumentException("The provider refused the request.");
        }, List.of());
        var agent = subAgents.builder(StubAgent.class, "merge_reviews", EmptyExecutionResult.class, model, "Merge the reviews.",
                List.of(), List.of()).build();

        var outcome = subAgents.runAsTask(usage, agent, () -> agent.work(userMessageContents("Merge")));

        assertThat(outcome.getExecutionStatus()).isEqualTo(ERROR);
        verify(usage).release(any());
        verify(usage, never()).logSummary(any());
    }

    @Test
    void runAsTask_shouldReturnTheResult_whenTheSummaryCannotBeLogged() {
        when(usage.release(any())).thenReturn(released);
        doThrow(new IllegalStateException("no prices")).when(usage).logSummary(released);
        var agent = agentAnswering(FINAL_RESULT);

        var outcome = subAgents.runAsTask(usage, agent, () -> agent.work(userMessageContents("Merge")));

        assertThat(outcome.resultOrThrow("no result")).isEqualTo(new EmptyExecutionResult(true, "done"));
    }

    private StubAgent agentAnswering(ScriptedToolCall answer) {
        var model = new FakeChatModel((_, _, _) -> answer, List.of());
        return subAgents.builder(StubAgent.class, "merge_reviews", EmptyExecutionResult.class, model, "Merge the reviews.", List.of(),
                List.of()).build();
    }
}
