// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import dev.langchain4j.data.message.SystemMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.orchestrator.OrchestratorConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;
import static org.quaia.orchestrator.agents.AgentRouterTest.busy;
import static org.quaia.orchestrator.agents.OrchestratorModels.ROUTING_OPERATION;

class OrchestratorPromptsTest {

    @ParameterizedTest
    @CsvSource({
            "routing, routing_prompt.md, justification",
            "multi_routing, multi_routing_prompt.md, justification"})
    void prompt_shouldLoadFromItsBundledFile(String agentDirectory, String fileName, String expectedPhrase) {
        var prompt = bundledPrompt(agentDirectory, fileName);

        assertThat(prompt).isNotBlank();
        assertThat(prompt.toLowerCase()).contains(expectedPhrase);
    }

    @Test
    void multiRoutingPrompt_shouldStateThatTheRunIsUnattended_andExcludeEveryAttendedAgent() {
        var prompt = bundledPrompt("multi_routing", "multi_routing_prompt.md").toLowerCase();

        assertThat(prompt).contains("fully automated, unattended ci/cd execution")
                .contains("exclude every agent which is supervised, operator-attended or interactive");
    }

    @Test
    void routingPrompt_shouldNameTheThreeDecisions() {
        var decisions = """
                Decide between exactly three results, each of which you return with its own result tool:

                - There is a registered agent that can execute the task and is currently available: select it by its ID. Only an \
                available agent may be selected.
                - There is at least one registered agent that could execute the task, but none of the suitable agents is currently \
                available.
                - No registered agent can execute the task at all, whatever its availability.""";

        assertThat(bundledPrompt("routing", "routing_prompt.md")).contains(decisions.replace("\n", System.lineSeparator()));
    }

    @Test
    void routingAgent_shouldRunWithTheRoutingPromptOfTheConfiguredVersion() {
        var scripted = new ScriptedOrchestratorModels();
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));

        routeOnce(scripted);

        assertThat(systemMessageOf(scripted)).isEqualTo(bundledPrompt("routing", "routing_prompt.md"));
    }

    @Test
    void routingAgent_shouldRunWithTheOverride_whenThePromptOverridesDirectoryHoldsOne(@TempDir Path overrides) throws IOException {
        var override = overrides.resolve("orchestrator/routing/v1.0.0/routing_prompt.md");
        Files.createDirectories(override.getParent());
        Files.write(override, List.of("# Role", "", "Route every task to the overriding agent."), UTF_8);
        var scripted = new ScriptedOrchestratorModels(Map.of("PROMPT_OVERRIDES_DIR", overrides.toString()));
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));

        routeOnce(scripted);

        assertThat(systemMessageOf(scripted)).isEqualTo(String.join(System.lineSeparator(), "# Role", "",
                "Route every task to the overriding agent."));
    }

    private static String bundledPrompt(String agentDirectory, String fileName) {
        return loadSystemPrompt(new OrchestratorConfig(), "orchestrator/%s".formatted(agentDirectory), "v1.0.0", fileName);
    }

    private static void routeOnce(ScriptedOrchestratorModels scripted) {
        var agent = scripted.models().routingAgent();
        scripted.models().run(agent, () -> agent.route(userMessageContents("task"))).resultOrThrow("no decision");
    }

    private static String systemMessageOf(ScriptedOrchestratorModels scripted) {
        return scripted.requestsOf(ROUTING_OPERATION).getFirst().messages().stream()
                .filter(SystemMessage.class::isInstance)
                .map(message -> ((SystemMessage) message).text())
                .findFirst()
                .orElseThrow();
    }
}
