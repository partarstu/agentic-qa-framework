// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RequirementsReviewCardFactoryTest {
    @Mock
    private RequirementsReviewAgentConfig config;

    @Test
    void agentCard_shouldAdvertiseTheRequirementsReviewerWithItsSkill() {
        when(config.getAgentVersion()).thenReturn("1.8.1");
        when(config.getModelName()).thenReturn("anthropic:claude-haiku-5-5");
        when(config.getExternalUrl()).thenReturn("http://requirements_review:8001");

        var card = new RequirementsReviewCardFactory(config).agentCard();

        assertThat(card.name()).isEqualTo("Jira Requirements Reviewer");
        assertThat(card.description()).isEqualTo("Model: anthropic:claude-haiku-5-5<br>Version: 1.8.1<br>Skill: Jira Requirements Review");
        assertThat(card.version()).isEqualTo("1.8.1");
        assertThat(card.supportedInterfaces()).singleElement()
                .satisfies(agentInterface -> assertThat(agentInterface.url()).isEqualTo("http://requirements_review:8001"));
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("jira-requirements-review");
            assertThat(skill.name()).isEqualTo("Jira Requirements Review");
            assertThat(skill.description()).isEqualTo("Review of requirements including Jira user stories, with attachments");
            assertThat(skill.tags()).containsExactly("qa");
        });
    }
}
