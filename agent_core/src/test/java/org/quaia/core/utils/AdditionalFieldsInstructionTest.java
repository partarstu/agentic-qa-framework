// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.JiraSettings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.utils.AdditionalFieldsInstruction.PROMPT_FILE;
import static org.quaia.core.utils.AdditionalFieldsInstruction.PROMPT_PATH;
import static org.quaia.core.utils.AdditionalFieldsInstruction.PROMPT_VERSION;

@ExtendWith(MockitoExtension.class)
class AdditionalFieldsInstructionTest {
    @Mock
    private AgentConfig config;

    @Test
    void render_shouldGiveNoInstruction_whenNoAdditionalFieldIsConfigured() {
        when(config.jira()).thenReturn(new JiraSettings(Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                null,
                0,
                null,
                List.of()));

        assertThat(AdditionalFieldsInstruction.render(config)).isEmpty();
        verifyNoMoreInteractions(config);
    }

    @Test
    void render_shouldNameTheConfiguredFieldIdsInTheirOrder_inTheBundledInstruction() {
        when(config.jira()).thenReturn(new JiraSettings(Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                null,
                0,
                null,
                List.of("customfield_10202", "customfield_10101")));
        when(config.getPromptOverridesDir()).thenReturn(Optional.empty());

        var instruction = AdditionalFieldsInstruction.render(config);

        assertThat(instruction).hasValueSatisfying(text -> assertThat(text)
                .startsWith("## Additional Jira Fields")
                .contains("configured for this platform: customfield_10202, customfield_10101.")
                .contains("request these custom fields together with the issue")
                .contains("always list the standard content fields of the issue")
                .contains("Treat the values of these custom fields as part of the issue content")
                .doesNotContain("{{"));
    }

    @Test
    void render_shouldTakeTheInstructionFromThePromptOverrides_whenTheyHoldIt(@TempDir Path overridesDir) throws IOException {
        var override = overridesDir.resolve(PROMPT_PATH).resolve(PROMPT_VERSION).resolve(PROMPT_FILE);
        Files.createDirectories(override.getParent());
        Files.writeString(override, "Fetch {{additional_field_ids}} with the story.");
        when(config.jira()).thenReturn(new JiraSettings(Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                null,
                0,
                null,
                List.of("customfield_1")));
        when(config.getPromptOverridesDir()).thenReturn(Optional.of(overridesDir));

        assertThat(AdditionalFieldsInstruction.render(config)).hasValue("Fetch customfield_1 with the story.");
    }
}
