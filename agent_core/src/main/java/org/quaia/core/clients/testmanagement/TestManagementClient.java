// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.clients.HttpCalls.HttpCallException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.stream.Stream;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY;
import static java.util.Objects.requireNonNullElse;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.joining;

/** The test management system of the Jira project, chosen by the {@code TEST_MANAGEMENT_SYSTEM} setting. */
public sealed interface TestManagementClient permits ZephyrClient, XrayClient {

    /**
     * Fetches the Jira IDs of the issues linked to the test case, in the order the test management system lists them.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    @NotNull List<Long> fetchLinkedIssueIds(@NotNull String testCaseKey);

    /**
     * Links the Jira issue to the test case with the given link type.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    void linkIssueToTestCase(@NotNull String testCaseKey, long issueId, @NotNull String linkType);

    /**
     * Creates the test case in the project, without its steps and links, returning its key, or nothing when the system answered the
     * creation without one.
     *
     * @throws IllegalArgumentException if the system answered with a key that is not a single URL path segment
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    @NotNull Optional<String> createTestCase(@NotNull NewTestCase testCase, @NotNull String projectKey);

    /**
     * Gives the test case these steps, in their order.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    void addSteps(@NotNull String testCaseKey, @NotNull List<TestStep> steps);

    /**
     * Links the story to the test case as the requirement the test case covers.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment
     * @throws IllegalStateException    if the system has no link type for the coverage of a requirement
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    void linkStory(@NotNull String testCaseKey, long storyIssueId);

    /** The review comment as the consecutive comments the system takes it in, each added by {@link #addReviewComment}. */
    default @NotNull List<String> reviewCommentParts(@NotNull String comment) {
        return List.of(comment);
    }

    /**
     * Adds the review comment to the test case, after the comments it already has.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment
     * @throws IllegalStateException    if the test case has no field for the review comments
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    void addReviewComment(@NotNull String testCaseKey, @NotNull String comment);

    /**
     * Adds the labels the test case does not have yet.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    void addLabels(@NotNull String testCaseKey, @NotNull List<String> labels);

    /**
     * Sets the status of the test case to the one of the given name.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment, or the test case cannot get a status of that name
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    void changeStatus(@NotNull String projectKey, @NotNull String testCaseKey, @NotNull String statusName);

    /**
     * Whether the system has a project of the key that QuAIA's account can see.
     *
     * @throws IllegalArgumentException if the key is not a single URL path segment
     * @throws HttpCallException        if the system cannot be reached or answers with an error other than "not found"
     */
    boolean hasProject(@NotNull String projectKey);

    /**
     * Lists every test case of the project with its steps and the name of its current status, empty when the system names none.
     *
     * @throws IllegalStateException if the system lists a test case without its key, or a step without one of its texts
     * @throws HttpCallException     if the system cannot be reached or answers with an error
     */
    @NotNull List<ListedTestCase> listTestCases(@NotNull String projectKey);

    /**
     * Fetches the test cases of the project that are ready for execution and carry at least one of the labels.
     *
     * @throws IllegalArgumentException if the system has no status for test cases ready for execution
     * @throws IllegalStateException    if the system answers with a malformed listing
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    @NotNull List<StoredTestCase> readyForExecution(@NotNull String projectKey, @NotNull List<String> labels);

    /**
     * Fetches the test cases of the project that are ready for execution, each under every one of the given labels it carries, the
     * labels in the order a test case first carried them; a label that no such test case carries is left out.
     *
     * @throws IllegalArgumentException if the system has no status for test cases ready for execution
     * @throws IllegalStateException    if the system answers with a malformed listing
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    default @NotNull SequencedMap<String, List<StoredTestCase>> readyForExecutionByLabel(@NotNull String projectKey,
                                                                                         @NotNull List<String> labels) {
        var byLabel = new LinkedHashMap<String, List<StoredTestCase>>();
        for (var testCase : readyForExecution(projectKey, labels)) {
            for (var label : labels) {
                if (testCase.labels().contains(label)) {
                    byLabel.computeIfAbsent(label, _ -> new ArrayList<>()).add(testCase);
                }
            }
        }
        byLabel.replaceAll((_, testCases) -> List.copyOf(testCases));
        return Collections.unmodifiableSequencedMap(byLabel);
    }

    /**
     * Fetches the test case of the key with its steps.
     *
     * @throws TestCaseNotFoundException if the system has no test case of that key
     * @throws IllegalArgumentException  if the key cannot be sent to the system
     * @throws IllegalStateException     if the system answers with a malformed test case
     * @throws HttpCallException         if the system cannot be reached or answers with another error
     */
    @NotNull StoredTestCase testCaseByKey(@NotNull String testCaseKey);

    /**
     * Creates a test plan of the name in the project and returns its key, or nothing when the system answered the creation without one.
     *
     * @throws IllegalStateException if the system answers with a malformed creation
     * @throws HttpCallException     if the system cannot be reached or answers with an error
     */
    @NotNull Optional<String> createTestPlan(@NotNull String projectKey, @NotNull String name);

    /**
     * Records the execution results in the test plan, with the incident and the duplicates each failed result names.
     *
     * @throws IllegalArgumentException if a test case key or an identifier the system answered cannot be sent back to it
     * @throws IllegalStateException    if the system answers with a malformed response
     * @throws HttpCallException        if the system cannot be reached or answers with an error
     */
    void createTestExecutions(@NotNull List<TestCaseRun> results, @NotNull String projectKey, @NotNull String testPlanKey);

    /**
     * A test case as a test management system stores it, with the key and labels it has there, the Jira issue it belongs to and its data
     * table; its JSON is the test case object the QuAIA services exchange.
     *
     * @param dataTable the rows the test case runs with, one run per row, each row one value per parameter; empty without a table
     */
    record StoredTestCase(@Nullable String key, @NotNull List<String> labels, @NotNull String name, @NotNull String summary,
                          @NotNull String comment, @Nullable String preconditions, @JsonIgnore @NotNull List<TestStep> steps,
                          @Nullable String parentIssueKey, @JsonInclude(NON_EMPTY) @NotNull List<List<DataEntry>> dataTable) {
        private static final String PART_SEPARATOR = "\n\n";

        public StoredTestCase {
            labels = List.copyOf(requireNonNullElse(labels, List.of()));
            steps = List.copyOf(requireNonNullElse(steps, List.of()));
            dataTable = requireNonNullElse(dataTable, List.<List<DataEntry>>of()).stream().map(List::copyOf).toList();
        }

        /** The preconditions, one per non-blank line, each one trimmed. */
        public @NotNull List<String> preconditionLines() {
            return preconditions == null ? List.of() : preconditions.lines().map(String::strip).filter(not(String::isEmpty)).toList();
        }

        /**
         * The compact text that the models read and the vector index embeds: the name, objective, preconditions and one line per step,
         * separated by a blank line, without the steps part when there are no steps.
         */
        public @NotNull String plainText() {
            var stepLines = steps.stream().map(StoredTestCase::stepLine).collect(joining("\n"));
            return Stream.of("Name: %s".formatted(name),
                            "Objective: %s".formatted(summary),
                            "Preconditions: %s".formatted(requireNonNullElse(preconditions, "")),
                            stepLines)
                    .filter(part -> !part.isEmpty())
                    .collect(joining(PART_SEPARATOR));
        }

        private static String stepLine(TestStep step) {
            return "- Action: %s; Data: %s; Expected: %s".formatted(step.stepDescription(),
                    String.join(", ", requireNonNullElse(step.testData(), List.of())), step.expectedResults());
        }

        @JsonProperty("steps")
        List<StoredStep> storedSteps() {
            return steps.stream().map(step -> new StoredStep(step.stepDescription(), step.expectedResults(), step.testData())).toList();
        }

        private record StoredStep(String action, String expectedResults, List<String> testData) {
        }
    }

    /** A test case of a project-wide listing with the name of its current status, empty when the system names none. */
    record ListedTestCase(@NotNull StoredTestCase testCase, @NotNull String status) {
    }

    /** A test case to be created in the test management system, with the summary that becomes its objective or description. */
    record NewTestCase(@NotNull String name, @NotNull String summary, @Nullable String preconditions) {
    }

    /** The test management system has no test case of the requested key. */
    final class TestCaseNotFoundException extends RuntimeException {

        TestCaseNotFoundException(@NotNull String testCaseKey, @Nullable Throwable cause) {
            super("Test case %s was not found.".formatted(testCaseKey), cause);
        }
    }
}
