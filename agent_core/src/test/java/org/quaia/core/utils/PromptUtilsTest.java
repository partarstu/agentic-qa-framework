// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PromptUtilsTest {

    @Test
    void loadSystemPrompt_ShouldLoadContent_WhenFileExists() {
        String content = PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt.md", null);
        assertThat(content).contains("This is a test prompt.")
                           .contains("It has multiple lines.");
    }

    @Test
    void loadSystemPrompt_ShouldThrowException_WhenFileDoesNotExist() {
        assertThatThrownBy(() -> PromptUtils.loadSystemPrompt("non-existent", "v1.0.0", "prompt.md", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Prompt file not found");
    }

    @Test
    void loadSystemPrompt_ShouldInjectIncludedFilesRecursively_WhenPromptContainsIncludeLines() {
        String content = PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt-with-include.md", null);

        assertThat(content).isEqualTo(String.join(System.lineSeparator(),
                "Before the fragment.", "Fragment line.", "This is a test prompt.", "It has multiple lines.", "After the fragment."));
    }

    @Test
    void loadSystemPrompt_ShouldThrowException_WhenIncludedFileDoesNotExist() {
        assertThatThrownBy(() -> PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt-with-missing-include.md", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Prompt file not found: prompt_templates/system/agents/test-agent/v1.0.0/missing-fragment.md");
    }

    @Test
    void loadSystemPrompt_ShouldThrowException_WhenPromptIncludesItself() {
        assertThatThrownBy(() -> PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt-including-itself.md", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Prompt include cycle: test-agent/v1.0.0/test-prompt-including-itself.md -> "
                        + "test-agent/v1.0.0/test-prompt-including-itself.md");
    }

    @Test
    void loadSystemPrompt_shouldLoadTheBundledPrompt_whenNoOverridesDirectoryIsGiven() {
        assertThat(PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt.md", null)).contains("This is a test prompt.");
    }

    @Test
    void loadSystemPrompt_shouldTakeTheOverride_whenTheOverridesDirectoryHoldsOneAtThePromptPath(@TempDir Path overrides)
            throws IOException {
        writeOverride(overrides, "test-prompt.md", "Overridden prompt.");

        assertThat(PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt.md", overrides)).isEqualTo("Overridden prompt.");
    }

    @Test
    void loadSystemPrompt_shouldTakeTheOverrideOfAnIncludedPrompt(@TempDir Path overrides) throws IOException {
        writeOverride(overrides, "test-fragment.md", "Overridden fragment.");

        assertThat(PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt-with-include.md", overrides))
                .isEqualTo(String.join(System.lineSeparator(), "Before the fragment.", "Overridden fragment.", "After the fragment."));
    }

    @Test
    void loadSystemPrompt_shouldFallBackToTheBundledPrompt_whenTheOverridesDirectoryHasNoOverrideForIt(@TempDir Path overrides) {
        assertThat(PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt.md", overrides)).contains("This is a test prompt.");
    }

    @Test
    void loadSystemPrompt_shouldFail_whenTheOverridesDirectoryIsMissing(@TempDir Path root) {
        var missing = root.resolve("missing");

        assertThatThrownBy(() -> PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt.md", missing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PROMPT_OVERRIDES_DIR")
                .hasMessageContaining(missing.toString());
    }

    @Test
    void loadSystemPrompt_shouldFailNamingTheMissingAndUnknownPlaceholders_whenAnOverrideChangesThem(@TempDir Path overrides)
            throws IOException {
        writeOverride(overrides, "test-prompt-with-placeholders.md", "Assign one of {{priority_values}} for {{project_key}}.");

        assertThatThrownBy(() -> PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt-with-placeholders.md", overrides))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing: [terminal_statuses]")
                .hasMessageContaining("unknown: [project_key]");
    }

    @Test
    void loadSystemPrompt_shouldTakeAnOverrideWithTheSamePlaceholders(@TempDir Path overrides) throws IOException {
        writeOverride(overrides, "test-prompt-with-placeholders.md", "Custom: {{terminal_statuses}} then {{priority_values}}.");

        assertThat(PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt-with-placeholders.md", overrides))
                .isEqualTo("Custom: {{terminal_statuses}} then {{priority_values}}.");
    }

    @Test
    void loadSystemPrompt_shouldRejectAnOverrideResolvingOutsideTheOverridesDirectory(@TempDir Path root) throws IOException {
        var overrides = Files.createDirectory(root.resolve("overrides"));
        Files.writeString(root.resolve("outside.md"), "Escaped.");
        writeOverride(overrides, "test-prompt.md", "{{> test-agent/v1.0.0/../../../outside.md}}");

        assertThatThrownBy(() -> PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-prompt.md", overrides))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("resolves outside");
    }

    private static void writeOverride(Path overrides, String fileName, String content) throws IOException {
        var directory = Files.createDirectories(overrides.resolve("test-agent").resolve("v1.0.0"));
        Files.writeString(directory.resolve(fileName), content);
    }

    @Test
    void loadSystemPrompt_ShouldThrowException_WhenTwoPromptsIncludeEachOther() {
        assertThatThrownBy(() -> PromptUtils.loadSystemPrompt("test-agent", "v1.0.0", "test-cycle-a.md", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Prompt include cycle: test-agent/v1.0.0/test-cycle-a.md -> test-agent/v1.0.0/test-cycle-b.md -> "
                        + "test-agent/v1.0.0/test-cycle-a.md");
    }
}
