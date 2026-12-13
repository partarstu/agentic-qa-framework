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
class IncidentAgentCardFactoryTest {
    @Mock
    private IncidentCreationAgentConfig config;

    @Test
    void agentCard_shouldPublishTheIncidentCreationCardFieldForField() {
        when(config.getAgentVersion()).thenReturn("1.6.0");
        when(config.getModelName()).thenReturn("anthropic:claude-haiku-5-5");
        when(config.getExternalUrl()).thenReturn("http://incident_creation:8001");

        var card = new IncidentAgentCardFactory(config).agentCard();

        assertThat(card.name()).isEqualTo("Incident Creation Agent");
        assertThat(card.description()).isEqualTo("Model: anthropic:claude-haiku-5-5<br>Version: 1.6.0<br>Skill: Incident Creation");
        assertThat(card.version()).isEqualTo("1.6.0");
        assertThat(card.defaultInputModes()).containsExactly("text");
        assertThat(card.defaultOutputModes()).containsExactly("text", "image");
        assertThat(card.capabilities().streaming()).isTrue();
        assertThat(card.capabilities().extensions()).isNullOrEmpty();
        assertThat(card.supportedInterfaces()).singleElement().satisfies(agentInterface -> {
            assertThat(agentInterface.protocolBinding()).isEqualTo("JSONRPC");
            assertThat(agentInterface.url()).isEqualTo("http://incident_creation:8001");
        });
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("incident-creation");
            assertThat(skill.name()).isEqualTo("Incident Creation");
            assertThat(skill.description()).isEqualTo("Creation of detailed incident reports in Jira based on test execution results");
            assertThat(skill.tags()).containsExactly("qa");
        });
    }
}
