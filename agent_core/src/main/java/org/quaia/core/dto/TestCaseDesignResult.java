// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import dev.langchain4j.model.output.structured.Description;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** The result of a finished design, filled from the design session except the model's comment. */
@Description("The result of the test case design")
public record TestCaseDesignResult(
        @Description(LLM_COMMENTS_DESCRIPTION)
        @Nullable String llmComments,
        @Description("The keys of the published test cases, in the design's order")
        @NotNull List<String> testCaseKeys,
        @Description("The number of reviews of the design")
        int iterations,
        @Description("Why the review loop stopped")
        @NotNull DesignStopReason stopReason,
        @Description("Each test case the review loop deleted, merged or restored, in the order it happened")
        @NotNull List<TestCaseChange> changes) implements FinalResult {

    public TestCaseDesignResult {
        testCaseKeys = List.copyOf(requireNonNull(testCaseKeys, "testCaseKeys is required"));
        requireNonNull(stopReason, "stopReason is required");
        changes = List.copyOf(requireNonNullElse(changes, List.of()));
    }

    /** A test case that the review loop deleted, merged into another one or restored, with the finding that caused it. */
    public record TestCaseChange(
            @Description("The name of the test case")
            @NotNull String testCaseName,
            @Description("What happened to the test case")
            @NotNull TestCaseChangeKind change,
            @Description("The description of the review finding that caused the change")
            @NotNull String finding) {
    }

    /** What the review loop did to a test case. */
    public enum TestCaseChangeKind {
        DELETED, MERGED, RESTORED;

        @JsonValue
        public @NotNull String value() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Why the generate-review-fix loop of a test case design stopped. */
    public enum DesignStopReason {
        CONVERGED, ITERATION_LIMIT, NO_PROGRESS;

        @JsonValue
        public @NotNull String value() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
