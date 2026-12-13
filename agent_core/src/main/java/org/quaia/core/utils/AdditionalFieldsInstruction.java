// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import dev.langchain4j.model.input.PromptTemplate;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.util.Map;
import java.util.Optional;

import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

/**
 * The instruction that makes an agent fetch the configured additional Jira custom fields with the issue and treat them as its content.
 */
public final class AdditionalFieldsInstruction {
    static final String PROMPT_PATH = "common/additional_fields";
    static final String PROMPT_VERSION = "v1.0.0";
    static final String PROMPT_FILE = "additional_fields_instruction.md";
    private static final String FIELD_IDS = "additional_field_ids";

    private AdditionalFieldsInstruction() {
    }

    /** The instruction naming the configured field IDs, or nothing when none is configured. */
    public static @NotNull Optional<String> render(@NotNull AgentConfig config) {
        var fieldIds = config.jira().additionalFieldIds();
        if (fieldIds.isEmpty()) {
            return Optional.empty();
        }
        var template = loadSystemPrompt(config, PROMPT_PATH, PROMPT_VERSION, PROMPT_FILE);
        return Optional.of(PromptTemplate.from(template).apply(Map.of(FIELD_IDS, String.join(", ", fieldIds))).text());
    }
}
