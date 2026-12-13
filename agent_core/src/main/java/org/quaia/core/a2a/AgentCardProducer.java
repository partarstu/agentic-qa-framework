// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.stream.Stream;

import static org.a2aproject.sdk.spec.TransportProtocol.JSONRPC;

/** Builds the agent card that every agent publishes, which differs between the agents only in what their {@link CardDeclaration} says. */
public final class AgentCardProducer {
    /** The card extension by which an agent declares how many tasks it runs at once, in its whole-number parameter below. */
    public static final String TASK_CAPACITY_EXTENSION_URI = "urn:quaia:extensions:task-capacity:v1";
    public static final String TASK_CAPACITY_PARAM = "capacity";
    private static final List<String> SKILL_TAGS = List.of("qa");
    /** The skill tag of an agent whose tasks wait for its operator, so that a caller gives them more time. */
    public static final String SUPERVISED_SKILL_TAG = "supervised";
    private static final List<String> TEXT_MODE = List.of("text");
    /** The input mode of an agent that takes its request as a JSON data part. */
    public static final List<String> DATA_MODE = List.of("application/json");
    private static final List<String> TEXT_AND_IMAGE_MODES = List.of("text", "image");
    private static final String SUB_AGENTS_HEADING = "Uses the following sub-agents:";
    // The orchestrator's dashboard renders the description as sanitized HTML clamped to two lines, hence the explicit breaks.
    private static final String LINE_BREAK = "<br>";

    private AgentCardProducer() {
    }

    public static @NotNull AgentCard agentCard(@NotNull AgentConfig config, @NotNull String agentName,
                                               @NotNull AgentSkillDeclaration skill) {
        return agentCard(config, CardDeclaration.of(agentName, skill));
    }

    public static @NotNull AgentCard agentCard(@NotNull AgentConfig config, @NotNull CardDeclaration declaration) {
        return new CardSpec(declaration.name(), description(config, declaration), config.getAgentVersion(), declaration.inputModes(),
                declaration.outputModes(), List.of(agentSkill(declaration.skill())), declaration.extensions(), config.getExternalUrl())
                .toAgentCard();
    }

    /** The extension that declares the number of tasks the agent runs at the same time. */
    public static @NotNull AgentExtension taskCapacityExtension(int capacity) {
        return AgentExtension.builder()
                .uri(TASK_CAPACITY_EXTENSION_URI)
                .description("The number of tasks the agent runs at the same time")
                .required(false)
                .params(Map.of(TASK_CAPACITY_PARAM, capacity))
                .build();
    }

    /** The description lines that list every sub-agent of an agent with the model it runs on, in the given order. */
    public static @NotNull List<String> subAgentLines(@NotNull SequencedMap<String, String> modelNamesBySubAgent) {
        var lines = new ArrayList<String>(modelNamesBySubAgent.size() + 1);
        lines.add(SUB_AGENTS_HEADING);
        modelNamesBySubAgent.forEach((subAgent, modelName) -> lines.add("%s — %s".formatted(subAgent, modelName)));
        return List.copyOf(lines);
    }

    private static String description(AgentConfig config, CardDeclaration declaration) {
        var lines = new ArrayList<String>();
        lines.add("Model: %s".formatted(config.getModelName()));
        lines.add("Version: %s".formatted(config.getAgentVersion()));
        lines.add("Skill: %s".formatted(declaration.skill().name()));
        lines.addAll(declaration.descriptionLines());
        return String.join(LINE_BREAK, lines);
    }

    private static AgentSkill agentSkill(AgentSkillDeclaration skill) {
        return AgentSkill.builder()
                .id(skill.id())
                .name(skill.name())
                .description(skill.description())
                .tags(Stream.concat(SKILL_TAGS.stream(), skill.tags().stream()).toList())
                .build();
    }

    /** The one skill an agent advertises on its card, with the tags it has besides the one every skill has. */
    public record AgentSkillDeclaration(@NotNull String id, @NotNull String name, @NotNull String description,
                                        @NotNull List<String> tags) {
        public AgentSkillDeclaration {
            tags = List.copyOf(tags);
        }

        public AgentSkillDeclaration(@NotNull String id, @NotNull String name, @NotNull String description) {
            this(id, name, description, List.of());
        }
    }

    /**
     * What one agent declares on its card: its name and skill, the lines its description adds after the model, the version and the
     * skill, the modes it takes and answers in and its extensions.
     */
    public record CardDeclaration(@NotNull String name, @NotNull AgentSkillDeclaration skill, @NotNull List<String> descriptionLines,
                                  @NotNull List<String> inputModes, @NotNull List<String> outputModes,
                                  @NotNull List<AgentExtension> extensions) {
        public CardDeclaration {
            descriptionLines = List.copyOf(descriptionLines);
            inputModes = List.copyOf(inputModes);
            outputModes = List.copyOf(outputModes);
            extensions = List.copyOf(extensions);
        }

        /** The declaration of an agent that takes text, answers in text and images and declares nothing beyond its name and skill. */
        public static @NotNull CardDeclaration of(@NotNull String name, @NotNull AgentSkillDeclaration skill) {
            return new CardDeclaration(name, skill, List.of(), TEXT_MODE, TEXT_AND_IMAGE_MODES, List.of());
        }
    }

    /**
     * What a card says about its endpoint; {@link #toAgentCard()} builds the card in the one shape every endpoint publishes, streaming over
     * one JSON-RPC interface.
     */
    public record CardSpec(@NotNull String name, @NotNull String description, @NotNull String version, @NotNull List<String> inputModes,
                           @NotNull List<String> outputModes, @NotNull List<AgentSkill> skills, @NotNull List<AgentExtension> extensions,
                           @NotNull String interfaceUrl) {
        public CardSpec {
            inputModes = List.copyOf(inputModes);
            outputModes = List.copyOf(outputModes);
            skills = List.copyOf(skills);
            extensions = List.copyOf(extensions);
        }

        public @NotNull AgentCard toAgentCard() {
            var capabilities = AgentCapabilities.builder().streaming(true);
            if (!extensions.isEmpty()) {
                capabilities.extensions(extensions);
            }
            return AgentCard.builder()
                    .name(name)
                    .description(description)
                    .version(version)
                    .capabilities(capabilities.build())
                    .defaultInputModes(inputModes)
                    .defaultOutputModes(outputModes)
                    .skills(skills)
                    .supportedInterfaces(List.of(new AgentInterface(JSONRPC.asString(), interfaceUrl)))
                    .build();
        }
    }
}
