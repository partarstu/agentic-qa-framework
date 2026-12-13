// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.quaia.ApiTestAgentConfig;
import org.quaia.core.a2a.AgentCardProducer;
import org.quaia.core.a2a.AgentCardProducer.AgentSkillDeclaration;
import org.quaia.core.a2a.AgentCardProducer.CardDeclaration;

import java.util.LinkedHashMap;
import java.util.List;

import static org.quaia.core.a2a.AgentCardProducer.subAgentLines;

@Factory
class ApiAgentCardFactory {
    private static final String AGENT_NAME = "API Test Execution Agent";
    private static final List<String> TEXT_MODE = List.of("text");
    private static final AgentSkillDeclaration SKILL = new AgentSkillDeclaration("api_test_execution", "API Test Execution",
            "Can execute API tests in a fully automated mode");

    private final ApiTestAgentConfig config;

    ApiAgentCardFactory(@NotNull ApiTestAgentConfig config) {
        this.config = config;
    }

    @Bean
    @Singleton
    @NotNull AgentCard agentCard() {
        var models = new LinkedHashMap<String, String>();
        models.put("Test Step Action Agent", config.getTestStepActionAgentModel());
        models.put("Precondition Action Agent", config.getPreconditionActionAgentModel());
        return AgentCardProducer.agentCard(config, new CardDeclaration(AGENT_NAME, SKILL, subAgentLines(models), AgentCardProducer.DATA_MODE, TEXT_MODE,
                List.of()));
    }
}
