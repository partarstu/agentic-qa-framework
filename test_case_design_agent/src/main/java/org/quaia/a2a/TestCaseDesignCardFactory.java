// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.core.a2a.AgentCardProducer;
import org.quaia.core.a2a.AgentCardProducer.AgentSkillDeclaration;

@Factory
public class TestCaseDesignCardFactory {
    static final String AGENT_NAME = "Test Case Design Agent";
    static final AgentSkillDeclaration SKILL = new AgentSkillDeclaration("test-case-design", "Test Case Design",
            "Design of the test cases of a Jira user story: generation, review and fixing in a loop, then saving, classification "
                    + "and publishing of the final review of every test case");

    private final TestCaseDesignAgentConfig agentConfig;

    public TestCaseDesignCardFactory(@NotNull TestCaseDesignAgentConfig agentConfig) {
        this.agentConfig = agentConfig;
    }

    @Bean
    @Singleton
    @NotNull AgentCard agentCard() {
        return AgentCardProducer.agentCard(agentConfig, AGENT_NAME, SKILL);
    }
}
