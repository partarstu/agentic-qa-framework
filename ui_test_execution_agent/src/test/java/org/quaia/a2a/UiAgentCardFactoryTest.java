// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.node.ExecutionRun.ExecutionMode;

import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.a2aproject.sdk.jsonrpc.common.json.JsonUtil.toJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.contentOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UiAgentCardFactoryTest {

    @Test
    void agentCard_shouldAdvertiseTheUnattendedSkill_inUnattendedMode() {
        AgentCard card = cardForMode(ExecutionMode.UNATTENDED);

        assertThat(card.name()).isEqualTo("UI Test Execution Agent (unattended)");
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("ui_test_execution_unattended");
            assertThat(skill.name()).isEqualTo("Unattended UI Test Execution");
            assertThat(skill.description()).contains("suitable for CI/CD");
            assertThat(skill.tags()).containsExactly("qa");
        });
    }

    @Test
    void agentCard_shouldAdvertiseTheSupervisedSkill_inSupervisedMode() {
        AgentCard card = cardForMode(ExecutionMode.SUPERVISED);

        assertThat(card.name()).isEqualTo("UI Test Execution Agent (supervised)");
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("ui_test_execution_supervised");
            assertThat(skill.name()).isEqualTo("Supervised UI Test Execution");
            assertThat(skill.description()).contains("operator panel", "not suitable for CI/CD");
            assertThat(skill.tags()).containsExactly("qa", "supervised");
        });
    }

    @Test
    void agentCard_shouldDescribeModelVersionAndSkillThenEverySubAgentWithItsModel() {
        UiTestAgentConfig config = mock(UiTestAgentConfig.class);
        when(config.getExecutionMode()).thenReturn(ExecutionMode.UNATTENDED);
        when(config.getModelName()).thenReturn("google-gla:main-model");
        when(config.getTestStepActionAgentModel()).thenReturn("test-step-model");
        when(config.getDbElementCandidateSelectionAgentModel()).thenReturn("db-selection-model");
        when(config.getAgentVersion()).thenReturn("1.0.0");
        when(config.getExternalUrl()).thenReturn("https://agent.example.test");

        AgentCard card = new UiAgentCardFactory(config).agentCard();

        assertThat(card.version()).isEqualTo("1.0.0");
        assertThat(card.supportedInterfaces()).singleElement()
                .satisfies(agentInterface -> assertThat(agentInterface.url()).isEqualTo("https://agent.example.test"));
        assertThat(card.description())
                .startsWith("Model: google-gla:main-model<br>Version: 1.0.0<br>Skill: Unattended UI Test Execution<br>")
                .contains("Skill: Unattended UI Test Execution<br>Uses the following sub-agents:<br>Knowledge Collection")
                .contains("<br>Test Step Action Agent — test-step-model<br>")
                .endsWith("<br>DB Element Selection Agent — db-selection-model");
        assertThat(card.defaultInputModes()).containsExactly("application/json");
    }

    @Test
    void agentCard_shouldEndTheDescriptionWithThePanelUrlAsPlainText_whenAnExternalPanelUrlIsConfigured() {
        UiTestAgentConfig config = mock(UiTestAgentConfig.class);
        when(config.getExecutionMode()).thenReturn(ExecutionMode.SUPERVISED);
        when(config.getAgentVersion()).thenReturn("1.0.0");
        when(config.getExternalUrl()).thenReturn("https://agent.example.test");
        when(config.getPanelExternalUrl()).thenReturn(Optional.of("https://203.0.113.7:8443"));

        AgentCard card = new UiAgentCardFactory(config).agentCard();

        assertThat(card.description()).endsWith("<br>Operator panel: https://203.0.113.7:8443");
    }

    @Test
    void agentCard_shouldHaveNoPanelLine_whenNoExternalPanelUrlIsConfigured() {
        assertThat(cardForMode(ExecutionMode.UNATTENDED).description()).doesNotContain("Operator panel");
    }

    @Test
    void agentCard_shouldPublishTheCardJsonOfTheUnattendedMode() throws Exception {
        var card = new UiAgentCardFactory(fullyConfigured(ExecutionMode.UNATTENDED)).agentCard();

        assertThat(toJson(card)).isEqualTo(contentOf(getClass().getResource("ui_agent_card_unattended.json"), UTF_8));
    }

    @Test
    void agentCard_shouldPublishTheCardJsonOfTheSupervisedMode() throws Exception {
        var card = new UiAgentCardFactory(fullyConfigured(ExecutionMode.SUPERVISED)).agentCard();

        assertThat(toJson(card)).isEqualTo(contentOf(getClass().getResource("ui_agent_card_supervised.json"), UTF_8));
    }

    private static UiTestAgentConfig fullyConfigured(ExecutionMode mode) {
        UiTestAgentConfig config = mock(UiTestAgentConfig.class);
        when(config.getExecutionMode()).thenReturn(mode);
        when(config.getAgentVersion()).thenReturn("1.4.2");
        when(config.getModelName()).thenReturn("google-gla:main-model");
        when(config.getExternalUrl()).thenReturn("https://agent.example.test");
        when(config.getKnowledgeCollectionElementResolutionAgentModel()).thenReturn("resolution-model");
        when(config.getKnowledgeSuggestionAgentModel()).thenReturn("suggestion-model");
        when(config.getUiStateCheckAgentModel()).thenReturn("state-check-model");
        when(config.getTestStepVerificationAgentModel()).thenReturn("step-verification-model");
        when(config.getPreconditionVerificationAgentModel()).thenReturn("precondition-verification-model");
        when(config.getTestStepActionAgentModel()).thenReturn("step-action-model");
        when(config.getPreconditionActionAgentModel()).thenReturn("precondition-action-model");
        when(config.getElementBoundingBoxAgentModel()).thenReturn("bounding-box-model");
        when(config.getUiElementVisualMatchAgentModel()).thenReturn("visual-match-model");
        when(config.getUiElementDescriptionExtractionAgentModel()).thenReturn("description-extraction-model");
        when(config.getUiElementDescriptionMatcherAgentModel()).thenReturn("description-matcher-model");
        when(config.getDbElementCandidateSelectionAgentModel()).thenReturn("db-selection-model");
        when(config.getPanelExternalUrl())
                .thenReturn(mode == ExecutionMode.SUPERVISED ? Optional.of("https://203.0.113.7:8443") : Optional.empty());
        return config;
    }

    private static AgentCard cardForMode(ExecutionMode mode) {
        UiTestAgentConfig config = mock(UiTestAgentConfig.class);
        when(config.getExecutionMode()).thenReturn(mode);
        when(config.getAgentVersion()).thenReturn("1.0.0");
        when(config.getExternalUrl()).thenReturn("https://agent.example.test");
        return new UiAgentCardFactory(config).agentCard();
    }
}
