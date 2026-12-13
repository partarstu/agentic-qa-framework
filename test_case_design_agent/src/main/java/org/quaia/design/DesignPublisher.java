// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.design.DesignSession.Completion;
import org.quaia.design.DesignSession.DuplicateCheck;
import org.quaia.design.PublishFailure.Write;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.ReviewFinding;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static java.util.Comparator.comparing;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toMap;
import static org.quaia.core.utils.CommonUtils.isBlank;
import static org.quaia.core.utils.MarkdownSections.bulletList;
import static org.quaia.core.utils.MarkdownSections.joinLines;
import static org.quaia.core.utils.MarkdownSections.joinSections;

/**
 * Publishes the test cases of a design to the test management system, each write only once, so that a repeated publish continues
 * after the last completed write.
 */
@Singleton
public class DesignPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(DesignPublisher.class);
    static final String REVIEW_COMPLETE_STATUS = "Review Complete";
    /** The longest text Jira takes in a field, which Xray stores the objective in. */
    static final int OBJECTIVE_LIMIT = 32_767;
    private static final String CRITERION_LINE = "%s: %s";
    private static final String DERIVED_CRITERION_LINE = "Derived acceptance criterion %s: %s";
    private static final String CRITERIA_TEXT_LEFT_OUT = "Criteria text left out: see %s.";
    private static final String INCOMPLETE = "%s (incomplete)";
    private static final DateTimeFormatter PUBLISH_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final Provider<TestManagementClient> testManagement;

    public DesignPublisher(@NotNull Provider<TestManagementClient> testManagement) {
        this.testManagement = testManagement;
    }

    /**
     * Creates every test case not created yet, one per request in the design's order, replacing its draft ID by its key right away, and
     * gives each its steps and its story link, unless an earlier attempt did.
     *
     * @throws IllegalStateException if the design has no story ID
     * @throws PublishFailure        if a write failed
     */
    public void save(@NotNull DesignSession session) {
        var storyId = session.storyId().orElseThrow(() -> new IllegalStateException(
                "The design of %s has no story to link its test cases to".formatted(session.storyKey())));
        var client = testManagement.get();
        for (var testCaseId : List.copyOf(session.testCases().sequencedKeySet())) {
            var key = session.isCreated(testCaseId) ? testCaseId : create(session, client, testCaseId);
            if (!session.isDone(key, Completion.STEPS)) {
                var steps = session.testCases().get(key).steps();
                var write = session.isCreatedInAnEarlierAttempt(key) ? Write.COMPLETING : Write.SAVING;
                run(write, key, () -> {
                    if (!steps.isEmpty()) {
                        client.addSteps(key, steps);
                    }
                });
                session.markDone(key, Completion.STEPS);
            }
            linkStory(session, client, key, storyId);
        }
    }

    /**
     * Links each existing test case that fully covers a test case the review deleted to the story, unless it is linked already, and adds
     * one comment that lists the deleted test cases it covers; nothing else of it changes.
     *
     * @throws PublishFailure if a write failed
     */
    public void updateCoveringTestCases(@NotNull DesignSession session) {
        var covered = coveredTestCases(session);
        if (covered.isEmpty()) {
            return;
        }
        var storyId = session.storyId().orElseThrow(() -> new IllegalStateException(
                "The design of %s has no story to link the covering test cases to".formatted(session.storyKey())));
        var client = testManagement.get();
        covered.forEach((key, testCases) -> {
            if (!session.isDone(key, Completion.STORY_LINK)) {
                if (call(Write.LINKING, key, () -> client.fetchLinkedIssueIds(key)).contains(storyId)) {
                    session.markDone(key, Completion.STORY_LINK);
                } else {
                    linkStory(session, client, key, storyId);
                }
            }
            addComment(session, client, key, () -> DuplicateCoverageComment.render(session, testCases));
            LOG.info("Recorded on {} that it fully covers {} deleted test case(s) of {}.", key, testCases.size(), session.storyKey());
        });
    }

    /**
     * Adds to each saved test case its review comment rendered from the design, then sets its status to
     * {@value #REVIEW_COMPLETE_STATUS}, unless an earlier attempt did; one test case at a time, since both read and rewrite it.
     *
     * @throws PublishFailure if a write failed
     */
    public void publishReviews(@NotNull DesignSession session) {
        var client = testManagement.get();
        for (var key : session.testCases().sequencedKeySet()) {
            addComment(session, client, key, () -> ReviewComment.render(session, key));
            if (!session.isDone(key, Completion.STATUS)) {
                run(Write.SETTING_STATUS, key, () -> client.changeStatus(session.projectKey(), key, REVIEW_COMPLETE_STATUS));
                session.markDone(key, Completion.STATUS);
                LOG.info("Set the status of the test case {} to '{}'.", key, REVIEW_COMPLETE_STATUS);
            }
        }
    }

    /** The error of a failed publish: the failed write and why, the attempts made and the test cases saved so far. */
    public static @NotNull String failureReport(@NotNull DesignSession session, @NotNull PublishFailure failure) {
        return "Publishing the test cases of %s failed: %s. Publishing attempts: %d. Test cases saved so far: %s.".formatted(
                session.storyKey(), failure.getMessage(), session.publishingAttempts(), savedTestCases(session).orElse("none"));
    }

    /** The keys of the test cases saved so far in the order of their creation, each incomplete one marked; empty before the first. */
    static @NotNull Optional<String> savedTestCases(@NotNull DesignSession session) {
        var saved = session.createdTestCaseKeys().stream()
                .map(key -> session.isComplete(key) ? key : INCOMPLETE.formatted(key))
                .collect(joining(", "));
        return saved.isEmpty() ? Optional.empty() : Optional.of(saved);
    }

    private static String create(DesignSession session, TestManagementClient client, String draftId) {
        var testCase = session.testCases().get(draftId);
        var key = call(Write.SAVING, testCase.name(), () -> client.createTestCase(asNewTestCase(session, testCase), session.projectKey())
                .orElseThrow(() -> new IllegalStateException("The test management system created the test case without a key")));
        session.markCreated(draftId, key);
        LOG.info("Saved the test case {} of {} as {}.", draftId, session.storyKey(), key);
        return key;
    }

    private static void linkStory(DesignSession session, TestManagementClient client, String key, long storyId) {
        if (!session.isDone(key, Completion.STORY_LINK)) {
            run(Write.LINKING, key, () -> client.linkStory(key, storyId));
            session.markDone(key, Completion.STORY_LINK);
        }
    }

    // A comment the system takes in several parts is continued after its last added part.
    private static void addComment(DesignSession session, TestManagementClient client, String key, Supplier<String> comment) {
        if (session.isDone(key, Completion.REVIEW_COMMENT)) {
            return;
        }
        var parts = client.reviewCommentParts(comment.get());
        for (int part = session.addedCommentParts(key); part < parts.size(); part++) {
            var text = parts.get(part);
            run(Write.COMMENTING, key, () -> client.addReviewComment(key, text));
            session.countAddedCommentPart(key);
        }
        session.markDone(key, Completion.REVIEW_COMMENT);
        LOG.info("Added the comment to the test case {} in {} part(s).", key, parts.size());
    }

    // Each existing test case with the test cases the review deleted because it fully covers them, with what both verify.
    private static SequencedMap<String, List<CoveredTestCase>> coveredTestCases(DesignSession session) {
        var covered = new LinkedHashMap<String, List<CoveredTestCase>>();
        session.deletedTestCases().forEach((testCaseId, deleted) -> {
            if (deleted.coveredByExisting()) {
                session.reportedExistingTestCases(testCaseId).stream()
                        .filter(OverlappingTestCase::fullyCovers)
                        .filter(overlap -> deleted.deletedBy().relatedTestCaseIds().contains(overlap.testCaseKey()))
                        .forEach(overlap -> covered.computeIfAbsent(overlap.testCaseKey(), _ -> new ArrayList<>())
                                .add(new CoveredTestCase(deleted.testCase(), overlap.overlapExplanation())));
            }
        });
        return covered;
    }

    private static void run(Write write, String testCase, Runnable call) {
        call(write, testCase, () -> {
            call.run();
            return null;
        });
    }

    private static <T> T call(Write write, String testCase, Supplier<T> call) {
        try {
            return call.get();
        } catch (PublishFailure failure) {
            throw failure;
        } catch (RuntimeException e) {
            throw new PublishFailure(write, testCase, e);
        }
    }

    private static NewTestCase asNewTestCase(DesignSession session, DesignedTestCase testCase) {
        return new NewTestCase(testCase.name(), objectiveOf(session, testCase), testCase.preconditions());
    }

    /**
     * The summary of the test case followed by the acceptance criteria it verifies, one per line with its ID and text, or by their IDs
     * alone when the texts would take the objective beyond {@value #OBJECTIVE_LIMIT} characters.
     */
    static @NotNull String objectiveOf(@NotNull DesignSession session, @NotNull DesignedTestCase testCase) {
        var criterionIds = testCase.acceptanceCriteriaIds();
        if (criterionIds.isEmpty()) {
            return testCase.summary();
        }
        var objective = joinSections(testCase.summary(), joinLines(criterionLines(session, criterionIds).toArray(String[]::new)));
        if (objective.length() <= OBJECTIVE_LIMIT) {
            return objective;
        }
        var idsOnly = joinLines(String.join(", ", criterionIds), CRITERIA_TEXT_LEFT_OUT.formatted(session.storyKey()));
        return joinSections(testCase.summary(), idsOnly);
    }

    private static List<String> criterionLines(DesignSession session, List<String> criterionIds) {
        var texts = session.acceptanceCriteria().stream().collect(toMap(AcceptanceCriterion::id, AcceptanceCriterion::text));
        var line = session.areCriteriaDerived() ? DERIVED_CRITERION_LINE : CRITERION_LINE;
        return criterionIds.stream().map(id -> line.formatted(id, texts.get(id))).toList();
    }

    private static String bold(String text) {
        return "**%s**".formatted(text);
    }

    /** A test case the review deleted because an existing test case fully covers it, with what both verify. */
    private record CoveredTestCase(DesignedTestCase testCase, String whatBothVerify) {
    }

    /** The Markdown comment on an existing test case that fully covers test cases the review deleted. */
    static final class DuplicateCoverageComment {
        static final String HEADING = "Duplicate coverage found by the test case design of %s (%s)";

        private DuplicateCoverageComment() {
        }

        private static @NotNull String render(@NotNull DesignSession session, @NotNull List<CoveredTestCase> covered) {
            var publishTime = PUBLISH_TIME.format(session.publishingStart().orElseGet(Instant::now));
            var heading = joinLines(bold(HEADING.formatted(session.storyKey(), publishTime)),
                    "These test cases were designed for %s but not created, because this test case fully covers them:".formatted(
                            session.storyKey()));
            var items = covered.stream().map(testCase -> joinLines(bold(testCase.testCase().name()),
                    "Both verify: %s".formatted(testCase.whatBothVerify()),
                    bulletList(criterionLines(session, testCase.testCase().acceptanceCriteriaIds())))).toList();
            return joinSections(heading, bulletList(items));
        }
    }

    /** The Markdown review comment of a saved test case: the review, its latest findings by severity and its duplicate check. */
    static final class ReviewComment {
        static final String REVIEW_COMMENT_HEADING = "Test case review";
        static final String DUPLICATE_CHECK_HEADING = "Duplicate check";
        static final String EXISTING_TEST_CASES_NOT_UPDATED = "The project's existing test cases could not be updated before this check; "
                + "test cases saved or changed since their last update were not compared.";

        private ReviewComment() {
        }

        /**
         * The comment of the test case: the review heading, its own findings and the whole-set findings it owns, the whole-set findings no
         * test case owns, then its duplicate check, which says so when the index of the existing test cases could not be updated.
         *
         * @throws IllegalStateException if the test case has no duplicate check
         */
        static @NotNull String render(@NotNull DesignSession session, @NotNull String testCaseKey) {
            var duplicateCheck = session.duplicateChecks().get(testCaseKey);
            if (duplicateCheck == null) {
                throw new IllegalStateException("The test case %s of %s has no duplicate check".formatted(testCaseKey, session.storyKey()));
            }
            var stopReason = session.stopReason()
                    .map(reason -> ", stop reason: %s".formatted(reason.value().replace('_', ' ')))
                    .orElse("");
            var headerLines = new ArrayList<>(List.of(bold(REVIEW_COMMENT_HEADING),
                    "Review iterations: %d%s.".formatted(session.iteration(), stopReason)));
            session.refinementNote(testCaseKey)
                    .ifPresent(note -> headerLines.add(note.commentLine(session.testCases().get(testCaseKey))));
            var header = joinLines(headerLines.toArray(String[]::new));
            var ownFindings = findingList(session, latestFindings(session, testCaseKey));
            var body = ownFindings.isEmpty() ? "No findings." : ownFindings;
            var unowned = findingList(session, session.suiteFindings().stream().filter(finding -> finding.ownerTestCaseId() == null)
                    .toList());
            var testSetSection = unowned.isEmpty() ? "" : joinLines(bold("Open findings of the test set"), unowned);
            var duplicateSection = renderDuplicateCheck(duplicateCheck);
            if (session.areExistingTestCasesNotUpdated()) {
                duplicateSection = joinLines(duplicateSection, EXISTING_TEST_CASES_NOT_UPDATED);
            }
            return joinSections(header, body, testSetSection, duplicateSection);
        }

        /** The duplicate check as the Markdown section of the review comment, with only the sub-sections that have overlaps. */
        static @NotNull String renderDuplicateCheck(@NotNull DuplicateCheck duplicateCheck) {
            var overlaps = duplicateCheck.overlappingTestCases();
            if (overlaps.isEmpty()) {
                return joinLines(bold(DUPLICATE_CHECK_HEADING), "No duplicate test cases found.");
            }
            return joinSections(bold(DUPLICATE_CHECK_HEADING),
                    overlapSection("Fully covered by:", overlaps.stream().filter(OverlappingTestCase::fullyCovers).toList()),
                    overlapSection("Partially overlapping with:", overlaps.stream().filter(overlap -> !overlap.fullyCovers()).toList()));
        }

        private static List<ReviewFinding> latestFindings(DesignSession session, String testCaseKey) {
            var ownedSuiteFindings = session.suiteFindings().stream().filter(finding -> testCaseKey.equals(finding.ownerTestCaseId()));
            return Stream.concat(session.findings().getOrDefault(testCaseKey, List.of()).stream(), ownedSuiteFindings).toList();
        }

        private static String findingList(DesignSession session, List<ReviewFinding> findings) {
            var mostSevereFirst = findings.stream().sorted(comparing(ReviewFinding::severity).reversed());
            return bulletList(mostSevereFirst.map(finding -> findingItem(session, finding)).toList());
        }

        private static String findingItem(DesignSession session, ReviewFinding finding) {
            var criterion = isBlank(finding.acceptanceCriterionId()) ? "" : " (%s)".formatted(finding.acceptanceCriterionId());
            var related = finding.relatedTestCaseIds().isEmpty()
                    ? ""
                    : "Related test cases: %s".formatted(finding.relatedTestCaseIds().stream()
                    .map(testCaseId -> relatedTestCaseName(session, testCaseId)).collect(joining(", ")));
            var heading = bold("[%s] %s".formatted(finding.severity().name(), finding.categoryLabel()));
            return joinLines("%s%s: %s".formatted(heading, criterion, finding.description()),
                    "Suggested fix: %s".formatted(finding.suggestedFix()), related);
        }

        // A deleted test case never got a key, so it is named by its name instead of its draft ID.
        private static String relatedTestCaseName(DesignSession session, String testCaseId) {
            var deleted = session.deletedTestCases().get(testCaseId);
            return deleted == null ? testCaseId : "\"%s\"".formatted(deleted.testCase().name());
        }

        private static String overlapSection(String title, List<OverlappingTestCase> overlaps) {
            if (overlaps.isEmpty()) {
                return "";
            }
            var items = overlaps.stream()
                    .map(overlap -> "%s: %s".formatted(bold(overlap.testCaseKey()), overlap.overlapExplanation()))
                    .toList();
            return joinLines(title, bulletList(items));
        }
    }
}
