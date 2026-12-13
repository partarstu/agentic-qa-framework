// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Test;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.orchestrator.agents.MultiRoutingAgent.SelectedAgents;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.NoSuitableAgent;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.orchestrator.agents.AgentRouterTest.noneSuitable;
import static org.quaia.orchestrator.agents.OrchestratorModels.MULTI_ROUTING_OPERATION;
import static org.quaia.orchestrator.agents.OrchestratorModels.ROUTING_OPERATION;

class RoutingAgentTest {
    private final ScriptedOrchestratorModels scripted = new ScriptedOrchestratorModels();

    @Test
    void routingAgent_shouldOfferOneResultToolPerDecisionKind_withEveryFieldRequired() {
        scripted.answerNext(ROUTING_OPERATION, noneSuitable("None."));
        var agent = scripted.models().routingAgent();

        var decision = scripted.models().run(agent, () -> agent.route(userMessageContents("task"))).getResultPayload();

        assertThat(decision).isEqualTo(new NoSuitableAgent("None."));
        assertThat(requiredFieldsByTool(ROUTING_OPERATION)).isEqualTo(Map.of(
                "selectAgent", List.of("agentId", "justification"),
                "reportSuitableAgentBusy", List.of("justification"),
                "reportNoSuitableAgent", List.of("justification"),
                "interruptExecution", List.of()));
    }

    @Test
    void multiRoutingAgent_shouldOfferTheSelectionResultTool_withAnOptionalJustification() {
        scripted.answerNext(MULTI_ROUTING_OPERATION, toolCall("endExecutionAndGetFinalResult", Map.of("result",
                Map.of("ids", List.of("agent-1")))));
        var agent = scripted.models().multiRoutingAgent();

        var selection = scripted.models().run(agent, () -> agent.selectAgents(userMessageContents("task"))).getResultPayload();

        assertThat(selection).isEqualTo(new SelectedAgents(List.of("agent-1"), ""));
        assertThat(requiredFieldsByTool(MULTI_ROUTING_OPERATION)).isEqualTo(Map.of(
                "endExecutionAndGetFinalResult", List.of("ids"),
                "interruptExecution", List.of()));
    }

    @Test
    void transientProviderFailureRetryPolicy_shouldAllowThreeRunsFiveAndTenSecondsApart_forBothRoutingAgents() {
        for (GenericAiAgent<?> agent : List.of(scripted.models().routingAgent(), scripted.models().multiRoutingAgent())) {
            var policy = agent.transientProviderFailureRetryPolicy();

            assertThat(policy.maxRetries()).isEqualTo(2);
            assertThat(policy.delayBeforeRetry(0)).isEqualTo(5_000);
            assertThat(policy.delayBeforeRetry(1)).isEqualTo(10_000);
        }
    }

    // The result tools take their result record as their one parameter, so a tool's fields are that record's properties.
    private Map<String, List<String>> requiredFieldsByTool(String operation) {
        return scripted.requestsOf(operation).getFirst().toolSpecifications().stream()
                .collect(Collectors.toMap(ToolSpecification::name, RoutingAgentTest::requiredFieldsOf));
    }

    private static List<String> requiredFieldsOf(ToolSpecification tool) {
        var parameters = tool.parameters().properties().values();
        if (parameters.size() == 1 && parameters.iterator().next() instanceof JsonObjectSchema result) {
            return result.required();
        }
        return List.of();
    }
}
