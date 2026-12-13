// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.model.output.structured.Description;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.dto.ReviewFinding.FindingAction;
import org.quaia.dto.ReviewFinding.FindingCategory;
import org.quaia.dto.ReviewFinding.FindingSeverity;

import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;

import static java.util.Arrays.stream;
import static java.util.Objects.requireNonNullElse;

@Description("One concrete problem found by a review, assigned to the single test case whose fix resolves it")
public record ReviewFinding(
        @JsonProperty(required = false)
        @Description("The ID of the only test case whose change resolves the finding, exactly as given; null only for a finding which "
                + "adds a new test case")
        @Nullable String ownerTestCaseId,
        @Description(FindingAction.DESCRIPTION)
        @NotNull FindingAction action,
        @Description("How much the finding endangers the test case's purpose")
        @NotNull FindingSeverity severity,
        @Description(FindingCategory.DESCRIPTION)
        @NotNull String category,
        @Description("What exactly is wrong and which concrete consequence it has")
        @NotNull String description,
        @Description("The concrete change which resolves the finding")
        @NotNull String suggestedFix,
        @JsonProperty(required = false)
        @Description("The ID of the affected acceptance criterion, exactly as given, or null when the finding concerns none")
        @Nullable String acceptanceCriterionId,
        @JsonProperty(required = false)
        @Description("The IDs of the other test cases involved, exactly as given, e.g. the duplicated one, the deleted one which a "
                + "modified test case takes over, or the deleted one which a new test case restores")
        @NotNull List<String> relatedTestCaseIds) {

    public ReviewFinding {
        relatedTestCaseIds = List.copyOf(requireNonNullElse(relatedTestCaseIds, List.of()));
    }

    /** The category in words, as a review comment shows it. */
    public @NotNull String categoryLabel() {
        return category.toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    /** This finding as one of the test case alone: owned by it and naming no related test case. */
    public @NotNull ReviewFinding ownedSolelyBy(@NotNull String testCaseId) {
        return new ReviewFinding(testCaseId, action, severity, category, description, suggestedFix, acceptanceCriterionId, List.of());
    }

    /** This finding with its owner and related test case IDs passed through the renaming. */
    public @NotNull ReviewFinding withTestCaseIds(@NotNull UnaryOperator<String> rename) {
        return new ReviewFinding(ownerTestCaseId == null ? null : rename.apply(ownerTestCaseId), action, severity, category, description,
                suggestedFix, acceptanceCriterionId, relatedTestCaseIds.stream().map(rename).toList());
    }

    /** What fixing a review finding does to the test cases. */
    public enum FindingAction {
        MODIFY, REMOVE_DUPLICATE_STEPS, DELETE_TEST_CASE, ADD_TEST_CASE;

        /** What each action does, one line per value, as the result schema tells the model. */
        public static final String DESCRIPTION = """
                What fixing the finding does:
                - MODIFY: changes the owner test case
                - REMOVE_DUPLICATE_STEPS: removes the steps of the owner test case which repeat what a related test case already verifies
                - DELETE_TEST_CASE: deletes the owner test case, because the related test cases fully cover it or it verifies nothing \
                required by the Jira issue
                - ADD_TEST_CASE: creates a new test case for a coverage gap and has no owner test case""";
    }

    /** The kinds of problem a review finding reports, besides those the instructions add. */
    public enum FindingCategory {
        WRONG_BEHAVIOUR, NOT_EXECUTABLE, COVERAGE_GAP, EXPECTED_RESULT, MISSING_STEP_OR_PRECONDITION, TEST_DATA, STEP_STRUCTURE,
        DUPLICATE_COVERAGE, UNNEEDED_TEST_CASE, NAMING;

        /** What each category means, one line per value, as the result schema tells the model. */
        public static final String DESCRIPTION = """
                The category of the problem:
                - WRONG_BEHAVIOUR: the test case verifies the wrong behaviour or contradicts the Jira issue
                - NOT_EXECUTABLE: a tester can't execute the test case
                - COVERAGE_GAP: an acceptance criterion, or a part of one, has no test case
                - EXPECTED_RESULT: a missing, vague or wrong expected result
                - MISSING_STEP_OR_PRECONDITION: a missing test step or precondition
                - TEST_DATA: test data which doesn't exercise the acceptance criterion, is missing or has no label
                - STEP_STRUCTURE: a badly formed test step, e.g. a verification inside an action or test data inside an action or \
                expected result
                - DUPLICATE_COVERAGE: the test case verifies what another test case of the set or an existing test case of the \
                project already verifies
                - UNNEEDED_TEST_CASE: the test case verifies nothing the Jira issue requires
                - NAMING: an imprecise or misleading name or summary
                Another category only when the instructions name it.""";
    }

    /** How much a review finding endangers the purpose of a test case, in rising order. */
    public enum FindingSeverity {
        LOW, MEDIUM, HIGH, CRITICAL;

        public boolean isAtLeast(@NotNull FindingSeverity threshold) {
            return compareTo(threshold) >= 0;
        }
    }
}
