// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;
import org.quaia.core.a2a.AgentCardProducer;
import org.quaia.core.a2a.AgentCardProducer.AgentSkillDeclaration;
import org.quaia.core.a2a.AgentCardProducer.CardDeclaration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;

import static java.util.Locale.ROOT;
import static org.quaia.core.a2a.AgentCardProducer.SUPERVISED_SKILL_TAG;
import static org.quaia.core.a2a.AgentCardProducer.subAgentLines;

@Factory
public class UiAgentCardFactory {
    private static final String AGENT_NAME = "UI Test Execution Agent";
    private static final List<String> TEXT_MODE = List.of("text");
    private static final AgentSkillDeclaration UNATTENDED_SKILL = new AgentSkillDeclaration("ui_test_execution_unattended",
            "Unattended UI Test Execution", "Can execute UI tests in a fully automated (unattended) mode, suitable for CI/CD pipelines");
    private static final AgentSkillDeclaration SUPERVISED_SKILL = new AgentSkillDeclaration("ui_test_execution_supervised",
            "Supervised UI Test Execution", """
            Can execute UI tests in supervised mode, allowing operator interaction during execution through the operator panel. \
            Operator-attended only, not suitable for CI/CD pipelines""", List.of(SUPERVISED_SKILL_TAG));

    private final UiTestAgentConfig config;

    public UiAgentCardFactory(@NotNull UiTestAgentConfig config) {
        this.config = config;
    }

    @Bean
    @Singleton
    public @NotNull AgentCard agentCard() {
        var mode = config.getExecutionMode();
        var skill = switch (mode) {
            case UNATTENDED -> UNATTENDED_SKILL;
            case SUPERVISED -> SUPERVISED_SKILL;
        };
        var name = "%s (%s)".formatted(AGENT_NAME, mode.name().toLowerCase(ROOT));
        return AgentCardProducer.agentCard(config, new CardDeclaration(name, skill, descriptionLines(), AgentCardProducer.DATA_MODE, TEXT_MODE,
                List.of()));
    }

    private List<String> descriptionLines() {
        var lines = new ArrayList<>(subAgentLines(subAgentModels()));
        config.getPanelExternalUrl().ifPresent(url -> lines.add("Operator panel: %s".formatted(url)));
        return lines;
    }

    private SequencedMap<String, String> subAgentModels() {
        var models = new LinkedHashMap<String, String>();
        models.put("Knowledge Collection Element Resolution Agent", config.getKnowledgeCollectionElementResolutionAgentModel());
        models.put("Knowledge Suggestion Agent", config.getKnowledgeSuggestionAgentModel());
        models.put("UI State Check Agent", config.getUiStateCheckAgentModel());
        models.put("Test Step Verification Agent", config.getTestStepVerificationAgentModel());
        models.put("Precondition Verification Agent", config.getPreconditionVerificationAgentModel());
        models.put("Test Step Action Agent", config.getTestStepActionAgentModel());
        models.put("Precondition Action Agent", config.getPreconditionActionAgentModel());
        models.put("Element Bounding Box Agent", config.getElementBoundingBoxAgentModel());
        models.put("UI Element Visual Match Agent", config.getUiElementVisualMatchAgentModel());
        models.put("UI Element Description Extraction Agent", config.getUiElementDescriptionExtractionAgentModel());
        models.put("UI Element Description Matcher Agent", config.getUiElementDescriptionMatcherAgentModel());
        models.put("DB Element Selection Agent", config.getDbElementCandidateSelectionAgentModel());
        return models;
    }
}
