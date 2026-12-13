// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.a2a.AgentCardProducer.SUPERVISED_SKILL_TAG;
import static org.quaia.orchestrator.integration.OrchestratorStack.EXECUTABLE_TEST_CASE_KEY;
import static org.quaia.orchestrator.integration.OrchestratorStack.EXECUTION_AGENT;

/** An execution agent restarted in another mode: the discovery takes over its new card, and its tasks get the time of that mode. */
@Tag("integration")
class ExecutionAgentModeIntegrationTest {
    private static final String SUPERVISED_VERSION = "9.9-smoke-supervised";
    private static final String UNATTENDED_VERSION = "9.9-smoke-unattended";
    private static final Duration EXECUTION_TIME = Duration.ofSeconds(3);

    @Test
    void executionAgent_shouldGetTheTaskTimeoutOfTheModeItsRediscoveredCardDeclares() {
        try (var stack = new OrchestratorStack(Map.of("TEST_EXECUTION_TASK_TIMEOUT_SECONDS", "1",
                "SUPERVISED_TEST_EXECUTION_TASK_TIMEOUT_SECONDS", "30"))) {
            stack.agents.get(EXECUTION_AGENT).answerCancelsWith(TASK_STATE_CANCELED);

            stack.serveExecutionAgentCard(SUPERVISED_VERSION, List.of(SUPERVISED_SKILL_TAG));
            stack.discover();

            assertThat(stack.agentNamed(EXECUTION_AGENT).path("version").asText()).isEqualTo(SUPERVISED_VERSION);
            var supervisedRun = executeManually(stack);
            assertThat(supervisedRun.status()).as(supervisedRun.body()).isEqualTo(200);

            stack.serveExecutionAgentCard(UNATTENDED_VERSION, List.of());
            stack.discover();

            assertThat(stack.agentNamed(EXECUTION_AGENT).path("version").asText()).isEqualTo(UNATTENDED_VERSION);
            var unattendedRun = executeManually(stack);
            assertThat(unattendedRun.status()).as(unattendedRun.body()).isEqualTo(504);
        }
    }

    private static OrchestratorStack.Answer executeManually(OrchestratorStack stack) {
        stack.answerExecutionsAfter(EXECUTION_TIME);
        var agentId = stack.agentNamed(EXECUTION_AGENT).path("id").asText();
        return stack.webhook("/execute-test", Map.of("testCaseKey", EXECUTABLE_TEST_CASE_KEY, "agentId", agentId));
    }
}
