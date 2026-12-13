// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import org.junit.jupiter.api.Test;
import org.quaia.core.a2a.TaskTokenUsage;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.model.ModelFactory.ThinkingEffort;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.SuitableAgentBusy;

import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.orchestrator.agents.AgentRouterTest.busy;
import static org.quaia.orchestrator.agents.OrchestratorModels.MULTI_ROUTING_OPERATION;
import static org.quaia.orchestrator.agents.OrchestratorModels.ROUTING_OPERATION;

class OrchestratorModelsTest {

    @Test
    void models_shouldComeFromTheModelFactoryOnTheConfiguredModel_withTheOrchestratorsThinkingLevelAndOutputCap() {
        var scripted = new ScriptedOrchestratorModels(Map.of("ORCHESTRATOR_THINKING_LEVEL", "none", "ORCHESTRATOR_MAX_OUTPUT_TOKENS",
                "1024"));

        var expected = new ModelSettings(ThinkingEffort.NONE, 1024);
        assertThat(scripted.settingsOf(ROUTING_OPERATION)).isEqualTo(expected);
        assertThat(scripted.settingsOf(MULTI_ROUTING_OPERATION)).isEqualTo(expected);
    }

    @Test
    void run_shouldLogTheUsageOfTheRunWithItsCost() {
        var scripted = new ScriptedOrchestratorModels();
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));

        var logged = loggedMessagesOf(TaskTokenUsage.class, () -> routeOnce(scripted));

        assertThat(logged).last().isEqualTo("""
                Token usage [anthropic:claude-haiku-5-5]: input=7, output=3, total=10, requests=1, tool_calls=1, cost=$0.0130""");
    }

    @Test
    void run_shouldLogTheUsageWithoutACost_whenTheModelIsNotPriced() {
        var scripted = new ScriptedOrchestratorModels(Map.of("MODEL_PRICING", "{}"));
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));

        var logged = loggedMessagesOf(TaskTokenUsage.class, () -> routeOnce(scripted));

        assertThat(logged).last().asString().endsWith("tool_calls=1, cost=n/a");
    }

    @Test
    void run_shouldLogTheUsageAndPassTheInterruptionOn_whenTheModelInterruptsTheRun() {
        var scripted = new ScriptedOrchestratorModels();
        scripted.answerNext(ROUTING_OPERATION, toolCall("interruptExecution", Map.of("reason", "Nothing matches.")));
        var agent = scripted.models().routingAgent();

        var logged = loggedMessagesOf(TaskTokenUsage.class, () -> assertThatThrownBy(
                () -> scripted.models().run(agent, () -> agent.route(userMessageContents("text"))))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("Nothing matches."));

        assertThat(logged).last().asString()
                .startsWith("Token usage [anthropic:claude-haiku-5-5]: input=7, output=3, total=10, requests=1, ");
    }

    @Test
    void run_shouldLogNoUsage_whenTheRunFails() {
        var scripted = new ScriptedOrchestratorModels();
        scripted.answerNext(ROUTING_OPERATION, (_, _, _) -> {
            throw new IllegalArgumentException("The provider refused the request.");
        });
        var agent = scripted.models().routingAgent();

        var logged = loggedMessagesOf(TaskTokenUsage.class, () -> assertThat(
                scripted.models().run(agent, () -> agent.route(userMessageContents("task"))).getExecutionStatus()).isEqualTo(ERROR));

        assertThat(logged).noneMatch(line -> line.startsWith("Token usage ["));
    }

    @Test
    void run_shouldAccountEveryRunAsATaskOfItsOwn_soThatEachGetsTheWholeTokenBudget() {
        var scripted = new ScriptedOrchestratorModels(Map.of("AGENT_TOKEN_BUDGET", "5"));
        scripted.answerNext(ROUTING_OPERATION, busy("First."));
        scripted.answerNext(ROUTING_OPERATION, busy("Second."));

        assertThat(routeOnce(scripted)).isEqualTo(new SuitableAgentBusy("First."));
        assertThat(routeOnce(scripted)).isEqualTo(new SuitableAgentBusy("Second."));
        assertThat(scripted.budgetManager().releaseTask(scripted.budgetManager().activeTaskId())).isEmpty();
    }

    @Test
    void run_shouldEndWithACancellationKeepingTheInterrupt_whenTheRunFailedOnAnInterruptedThread() {
        var scripted = new ScriptedOrchestratorModels();
        scripted.answerNext(ROUTING_OPERATION, (_, _, _) -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The request was interrupted.");
        });

        try {
            assertThatThrownBy(() -> routeOnce(scripted))
                    .isInstanceOf(CancellationException.class)
                    .hasMessage("The model run for routing a task to a registered agent was cancelled.")
                    .cause().hasMessageContaining("The request was interrupted.");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private static RoutingDecision routeOnce(ScriptedOrchestratorModels scripted) {
        var agent = scripted.models().routingAgent();
        return scripted.models().run(agent, () -> agent.route(userMessageContents("task"))).resultOrThrow("no decision");
    }
}
