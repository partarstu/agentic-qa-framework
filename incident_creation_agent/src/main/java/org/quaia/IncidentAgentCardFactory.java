// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.a2a.AgentCardProducer;
import org.quaia.core.a2a.AgentCardProducer.AgentSkillDeclaration;

@Factory
public class IncidentAgentCardFactory {
    static final String AGENT_NAME = "Incident Creation Agent";
    static final AgentSkillDeclaration SKILL = new AgentSkillDeclaration("incident-creation", "Incident Creation",
            "Creation of detailed incident reports in Jira based on test execution results");

    private final IncidentCreationAgentConfig agentConfig;

    public IncidentAgentCardFactory(@NotNull IncidentCreationAgentConfig agentConfig) {
        this.agentConfig = agentConfig;
    }

    @Bean
    @Singleton
    @NotNull AgentCard agentCard() {
        return AgentCardProducer.agentCard(agentConfig, AGENT_NAME, SKILL);
    }
}
