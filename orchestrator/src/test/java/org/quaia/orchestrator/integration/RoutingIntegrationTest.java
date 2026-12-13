// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.integration;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.quaia.core.model.ModelFactory.ThinkingEffort;

import java.util.List;
import java.util.Map;

import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.orchestrator.integration.OrchestratorStack.ROUTING;
import static org.quaia.orchestrator.integration.OrchestratorStack.STORY_KEY;

/** The routing model's request for a requirements review: its result tools and its thinking setting. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RoutingIntegrationTest {
    private OrchestratorStack stack;

    @BeforeAll
    void reviewTheStory() {
        stack = new OrchestratorStack();
        stack.webhook("/new-requirements-available", Map.of("issueKey", STORY_KEY));
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @Test
    void routingRequests_shouldOfferThreeResultToolsWithTheirRequiredFields_andRunWithThinkingOff() {
        var requests = stack.modelRequestsOf(ROUTING);

        assertThat(requests).isNotEmpty().allSatisfy(request -> assertThat(request.toolSpecifications().stream()
                .filter(tool -> !tool.name().equals("interruptExecution"))
                .collect(toMap(ToolSpecification::name, RoutingIntegrationTest::requiredDecisionFields)))
                .containsOnly(Map.entry("selectAgent", List.of("agentId", "justification")),
                        Map.entry("reportSuitableAgentBusy", List.of("justification")),
                        Map.entry("reportNoSuitableAgent", List.of("justification"))));
        assertThat(stack.modelSettingsOf(ROUTING).thinkingEffort()).isEqualTo(ThinkingEffort.NONE);
    }

    // Every field of a decision is required, so the model cannot return a partial decision.
    private static List<String> requiredDecisionFields(ToolSpecification tool) {
        assertThat(tool.parameters().required()).containsExactly("decision");
        var decision = (JsonObjectSchema) tool.parameters().properties().get("decision");
        assertThat(decision.required()).containsExactlyInAnyOrderElementsOf(decision.properties().keySet());
        return List.copyOf(decision.required());
    }
}
