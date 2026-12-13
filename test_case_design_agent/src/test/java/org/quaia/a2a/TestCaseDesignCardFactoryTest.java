// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.TestCaseDesignAgentConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TestCaseDesignCardFactoryTest {
    @Mock
    private TestCaseDesignAgentConfig config;

    @Test
    void agentCard_shouldAdvertiseTheTestCaseDesignAgentWithItsSkill() {
        when(config.getAgentVersion()).thenReturn("1.6.1");
        when(config.getModelName()).thenReturn("anthropic:claude-haiku-5-5");
        when(config.getExternalUrl()).thenReturn("http://test_case_design:8005");

        var card = new TestCaseDesignCardFactory(config).agentCard();

        assertThat(card.name()).isEqualTo("Test Case Design Agent");
        assertThat(card.description()).isEqualTo("Model: anthropic:claude-haiku-5-5<br>Version: 1.6.1<br>Skill: Test Case Design");
        assertThat(card.version()).isEqualTo("1.6.1");
        assertThat(card.capabilities().streaming()).isTrue();
        assertThat(card.defaultInputModes()).containsExactly("text");
        assertThat(card.defaultOutputModes()).containsExactly("text", "image");
        assertThat(card.supportedInterfaces()).singleElement()
                .satisfies(agentInterface -> assertThat(agentInterface.url()).isEqualTo("http://test_case_design:8005"));
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("test-case-design");
            assertThat(skill.name()).isEqualTo("Test Case Design");
            assertThat(skill.description()).isEqualTo("Design of the test cases of a Jira user story: generation, review and fixing in "
                    + "a loop, then saving, classification and publishing of the final review of every test case");
            assertThat(skill.tags()).containsExactly("qa");
        });
    }
}
