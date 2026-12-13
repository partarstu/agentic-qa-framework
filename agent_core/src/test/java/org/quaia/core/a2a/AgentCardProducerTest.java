// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.AgentCardProducer.AgentSkillDeclaration;
import org.quaia.core.a2a.AgentCardProducer.CardDeclaration;
import org.quaia.core.a2a.AgentCardProducer.CardSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.a2aproject.sdk.jsonrpc.common.json.JsonUtil.toJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.contentOf;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentCardProducerTest {
    private static final AgentSkillDeclaration SKILL = new AgentSkillDeclaration("test-skill", "Test Skill",
            "Skill used by the unit-test agent");

    @Mock
    private AgentConfig config;

    @Test
    void agentCard_shouldPublishTheCardShapeOfAQuaiaAgentWithItsNameAndSkill() {
        stubConfig();

        var card = AgentCardProducer.agentCard(config, "test-agent", SKILL);

        assertThat(card.name()).isEqualTo("test-agent");
        assertThat(card.description()).isEqualTo("Model: openai:test-model<br>Version: 2.5<br>Skill: Test Skill");
        assertThat(card.version()).isEqualTo("2.5");
        assertThat(card.defaultInputModes()).containsExactly("text");
        assertThat(card.defaultOutputModes()).containsExactly("text", "image");
        assertThat(card.capabilities().streaming()).isTrue();
        assertThat(card.capabilities().extensions()).isNullOrEmpty();
        assertThat(card.documentationUrl()).isNull();
        assertThat(card.supportedInterfaces()).singleElement().satisfies(agentInterface -> {
            assertThat(agentInterface.protocolBinding()).isEqualTo("JSONRPC");
            assertThat(agentInterface.url()).isEqualTo("http://test_agent:8000");
        });
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("test-skill");
            assertThat(skill.name()).isEqualTo("Test Skill");
            assertThat(skill.description()).isEqualTo("Skill used by the unit-test agent");
            assertThat(skill.tags()).containsExactly("qa");
        });
    }

    @Test
    void agentCard_shouldPublishTheCardJsonOfAQuaiaAgentUnchanged() throws Exception {
        stubConfig();

        var card = AgentCardProducer.agentCard(config, "test-agent", SKILL);

        assertThat(toJson(card)).isEqualTo(contentOf(getClass().getResource("quaia_agent_card.json"), UTF_8));
    }

    @Test
    void agentCard_shouldAddTheDeclaredLinesModesAndExtensions_toTheSharedShape() {
        stubConfig();
        var extension = AgentCardProducer.taskCapacityExtension(3);
        var declaration = new CardDeclaration("Declared Agent", SKILL, List.of("First line", "Second line"), List.of("application/json"),
                List.of("text"), List.of(extension));

        var card = AgentCardProducer.agentCard(config, declaration);

        assertThat(card.name()).isEqualTo("Declared Agent");
        assertThat(card.description())
                .isEqualTo("Model: openai:test-model<br>Version: 2.5<br>Skill: Test Skill<br>First line<br>Second line");
        assertThat(card.version()).isEqualTo("2.5");
        assertThat(card.defaultInputModes()).containsExactly("application/json");
        assertThat(card.defaultOutputModes()).containsExactly("text");
        assertThat(card.capabilities().extensions()).containsExactly(extension);
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("test-skill");
            assertThat(skill.tags()).containsExactly("qa");
        });
        assertThat(card.supportedInterfaces()).singleElement()
                .satisfies(agentInterface -> assertThat(agentInterface.url()).isEqualTo("http://test_agent:8000"));
    }

    @Test
    void agentCard_shouldAddTheSkillsOwnTags_afterTheSharedOne() {
        stubConfig();
        var supervisedSkill = new AgentSkillDeclaration("supervised-skill", "Supervised Skill", "Waits for its operator",
                List.of(AgentCardProducer.SUPERVISED_SKILL_TAG));

        var card = AgentCardProducer.agentCard(config, CardDeclaration.of("Supervised Agent", supervisedSkill));

        assertThat(card.skills()).singleElement().satisfies(skill -> assertThat(skill.tags()).containsExactly("qa", "supervised"));
    }

    @Test
    void taskCapacityExtension_shouldDeclareTheCapacityInTheOptionalTaskCapacityExtension() {
        var extension = AgentCardProducer.taskCapacityExtension(4);

        assertThat(extension.uri()).isEqualTo("urn:quaia:extensions:task-capacity:v1");
        assertThat(extension.description()).isEqualTo("The number of tasks the agent runs at the same time");
        assertThat(extension.required()).isFalse();
        assertThat(extension.params()).isEqualTo(Map.of("capacity", 4));
    }

    @Test
    void subAgentLines_shouldListEverySubAgentWithItsModelInTheGivenOrder_afterTheHeading() {
        var models = new LinkedHashMap<String, String>();
        models.put("Second Agent", "model-b");
        models.put("First Agent", "model-a");

        assertThat(AgentCardProducer.subAgentLines(models))
                .containsExactly("Uses the following sub-agents:", "Second Agent — model-b", "First Agent — model-a");
    }

    private void stubConfig() {
        when(config.getAgentVersion()).thenReturn("2.5");
        when(config.getModelName()).thenReturn("openai:test-model");
        when(config.getExternalUrl()).thenReturn("http://test_agent:8000");
    }

    @Nested
    class CardDeclarationTests {
        @Test
        void of_shouldDeclareTextInAndTextAndImagesOut_withNoLinesAndNoExtensions() {
            var declaration = CardDeclaration.of("Agent", SKILL);

            assertThat(declaration.name()).isEqualTo("Agent");
            assertThat(declaration.skill()).isEqualTo(SKILL);
            assertThat(declaration.descriptionLines()).isEmpty();
            assertThat(declaration.inputModes()).containsExactly("text");
            assertThat(declaration.outputModes()).containsExactly("text", "image");
            assertThat(declaration.extensions()).isEmpty();
        }

        @Test
        void constructor_shouldKeepCopiesOfTheLists_whenTheCallerChangesItsOwnAfterwards() {
            var lines = new ArrayList<>(List.of("line"));

            var declaration = new CardDeclaration("Agent", SKILL, lines, List.of("text"), List.of("text"), List.of());
            lines.add("added later");

            assertThat(declaration.descriptionLines()).containsExactly("line");
            assertThatThrownBy(() -> declaration.descriptionLines().add("more")).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Nested
    class CardSpecTests {
        private static final AgentSkill SKILL = AgentSkill.builder().id("skill").name("Skill").description("A skill").tags(List.of("qa"))
                .build();

        @Test
        void toAgentCard_shouldPublishTheSpecAsAStreamingCardWithOneJsonRpcInterface() {
            var extension = AgentExtension.builder().uri("urn:test").description("A test extension").required(false)
                    .params(Map.of("capacity", 2)).build();
            var spec = new CardSpec("Agent", "Description", "3.1.0", List.of("text"), List.of("application/json"), List.of(SKILL),
                    List.of(extension), "http://agent-host:8001");

            var card = spec.toAgentCard();

            assertThat(card.name()).isEqualTo("Agent");
            assertThat(card.description()).isEqualTo("Description");
            assertThat(card.version()).isEqualTo("3.1.0");
            assertThat(card.defaultInputModes()).containsExactly("text");
            assertThat(card.defaultOutputModes()).containsExactly("application/json");
            assertThat(card.skills()).containsExactly(SKILL);
            assertThat(card.capabilities().streaming()).isTrue();
            assertThat(card.capabilities().pushNotifications()).isFalse();
            assertThat(card.capabilities().extensions()).containsExactly(extension);
            assertThat(card.documentationUrl()).isNull();
            assertThat(card.supportedInterfaces()).singleElement().satisfies(agentInterface -> {
                assertThat(agentInterface.protocolBinding()).isEqualTo("JSONRPC");
                assertThat(agentInterface.url()).isEqualTo("http://agent-host:8001");
            });
        }

        @Test
        void toAgentCard_shouldLeaveTheExtensionsOut_whenTheSpecHasNone() {
            var spec = new CardSpec("Agent", "Description", "3.1.0", List.of("text"), List.of("text"), List.of(SKILL), List.of(),
                    "http://agent-host:8001");

            var card = spec.toAgentCard();

            assertThat(card.capabilities().extensions()).isNull();
        }
    }
}
