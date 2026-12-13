// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.model.output.structured.Description;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.utils.MarkdownSections;

import java.util.List;

import static java.util.Objects.requireNonNullElse;

@Description("A test case of a design, traced to the acceptance criteria it verifies")
public record DesignedTestCase(
        @JsonProperty(required = false)
        @Description("The ID or key of the test case, none for a new test case")
        @Nullable String key,
        @Description("The list of the labels which were assigned to this test case, should be empty for a newly created test case")
        @NotNull List<String> labels,
        @Description("The name of this test case")
        @NotNull String name,
        @Description("The objective of this test case")
        @NotNull String summary,
        @Description("Any important comments or warnings from your side")
        @NotNull String comment,
        @JsonProperty(required = false)
        @Description("Any preconditions relevant for this test case")
        @Nullable String preconditions,
        @Description("Test steps of this test case")
        @NotNull List<TestStep> steps,
        @JsonProperty(required = false)
        @Description("The Jira issue key to which this test case is related and will be linked to")
        @Nullable String parentIssueKey,
        @Description("The IDs of the given acceptance criteria which this test case verifies, exactly as given")
        @NotNull List<String> acceptanceCriteriaIds) implements FinalResult {

    public DesignedTestCase {
        if (acceptanceCriteriaIds == null) {
            throw new IllegalArgumentException("The test case '%s' names no acceptance criteria it verifies".formatted(name));
        }
        labels = List.copyOf(requireNonNullElse(labels, List.of()));
        steps = List.copyOf(requireNonNullElse(steps, List.of()));
        acceptanceCriteriaIds = List.copyOf(acceptanceCriteriaIds);
    }

    public @NotNull DesignedTestCase withKey(@Nullable String newKey) {
        return new DesignedTestCase(newKey, labels, name, summary, comment, preconditions, steps, parentIssueKey, acceptanceCriteriaIds);
    }

    public @NotNull DesignedTestCase withPreconditionsAndSteps(@Nullable String newPreconditions, @NotNull List<TestStep> newSteps) {
        return new DesignedTestCase(key, labels, name, summary, comment, newPreconditions, newSteps, parentIssueKey, acceptanceCriteriaIds);
    }

    /** This test case as a test management system stores it, without the acceptance criteria it verifies. */
    public @NotNull StoredTestCase stored() {
        return new StoredTestCase(key, labels, name, summary, comment, preconditions, steps, parentIssueKey, List.of());
    }

    /** The compact text of a test case of a design, which the models read. */
    public static final class TestCaseText {
        private static final String PART_SEPARATOR = "\n\n";

        private TestCaseText() {
        }

        /** The compact text followed by the IDs of the acceptance criteria the test case verifies. */
        public static @NotNull String designed(@NotNull DesignedTestCase testCase) {
            var criteria = String.join(", ", testCase.acceptanceCriteriaIds());
            return "%s%sAcceptance criteria: %s".formatted(testCase.stored().plainText(), PART_SEPARATOR, criteria);
        }

        /** The designed text as a Markdown section of the level under the title. */
        public static @NotNull String section(int level, @NotNull String title, @NotNull DesignedTestCase testCase) {
            return MarkdownSections.section(level, title, designed(testCase));
        }
    }
}
