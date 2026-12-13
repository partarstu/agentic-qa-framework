// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import dev.langchain4j.data.message.TextContent;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChange;
import org.quaia.design.DesignSession.Completion;
import org.quaia.design.DesignSession.DeletedTestCase;
import org.quaia.design.DesignSession.DuplicateCheck;
import org.quaia.design.DesignSession.PreviousReview;
import org.quaia.design.DesignSession.RefinementNote;
import org.quaia.design.PublishFailure.Write;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.ReviewFinding;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.DELETED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.MERGED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.RESTORED;
import static org.quaia.dto.DesignFixtures.finding;
import static org.quaia.dto.DesignFixtures.testCase;
import static org.quaia.dto.ReviewFinding.FindingAction.ADD_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.MODIFY;
import static org.quaia.dto.ReviewFinding.FindingCategory.COVERAGE_GAP;
import static org.quaia.dto.ReviewFinding.FindingCategory.DUPLICATE_COVERAGE;
import static org.quaia.dto.ReviewFinding.FindingCategory.EXPECTED_RESULT;
import static org.quaia.dto.ReviewFinding.FindingCategory.UNNEEDED_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingSeverity.CRITICAL;
import static org.quaia.dto.ReviewFinding.FindingSeverity.HIGH;
import static org.quaia.dto.ReviewFinding.FindingSeverity.LOW;
import static org.quaia.dto.ReviewFinding.FindingSeverity.MEDIUM;

class DesignSessionTest {

    @Test
    void projectKey_shouldBeTheStoryKeyBeforeItsLastHyphen() {
        assertThat(new DesignSession("MY_PROJ-42").projectKey()).isEqualTo("MY_PROJ");
    }

    @Test
    void newSession_shouldHaveNoStoryIdCriteriaTestCasesDeletionsReviewsOrStopReason() {
        var session = new DesignSession("PROJ-1");

        assertThat(session.storyKey()).isEqualTo("PROJ-1");
        assertThat(session.storyId()).isEmpty();
        assertThat(session.acceptanceCriteria()).isEmpty();
        assertThat(session.testCases()).isEmpty();
        assertThat(session.deletedTestCases()).isEmpty();
        assertThat(session.previousReviews()).isEmpty();
        assertThat(session.findings()).isEmpty();
        assertThat(session.suiteFindings()).isEmpty();
        assertThat(session.duplicateChecks()).isEmpty();
        assertThat(session.iteration()).isZero();
        assertThat(session.stopReason()).isEmpty();
    }

    @Test
    void addDraft_shouldAssignSequentialDraftIds_andMarkTheTestCasesChanged() {
        var session = new DesignSession("PROJ-1");

        var first = session.addDraft(testCase("a"));
        var second = session.addDraft(testCase("b"));

        assertThat(List.of(first, second)).containsExactly("DRAFT-1", "DRAFT-2");
        assertThat(session.testCases().get(second).name()).isEqualTo("b");
        assertThat(session.changedTestCaseIds()).containsExactlyInAnyOrder("DRAFT-1", "DRAFT-2");
    }

    @Test
    void addDraft_shouldNeverReuseADraftId_afterADeletion() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.delete("DRAFT-1", finding("DRAFT-1", MEDIUM, DUPLICATE_COVERAGE, List.of(), DELETE_TEST_CASE), DELETED);

        assertThat(session.addDraft(testCase("b"))).isEqualTo("DRAFT-2");
    }

    @Test
    void blockingFindings_shouldBeThoseAtOrAboveTheSeverityOfBothReviews_andBeDroppedTogether() {
        var session = new DesignSession("PROJ-1");
        var medium = finding("DRAFT-1", MEDIUM);
        var low = finding("DRAFT-1", LOW);
        var critical = finding(null, CRITICAL, COVERAGE_GAP, List.of(), ADD_TEST_CASE);
        session.setFindings("DRAFT-1", List.of(medium, low));
        session.setSuiteFindings(List.of(critical));

        assertThat(session.blockingFindings(MEDIUM)).containsExactly(medium, critical);
        assertThat(session.blockingFindings(CRITICAL)).containsExactly(critical);

        session.dropBlockingFindings(MEDIUM);

        assertThat(session.findings()).isEqualTo(Map.of("DRAFT-1", List.of(low)));
        assertThat(session.suiteFindings()).isEmpty();
    }

    @Test
    void delete_shouldKeepTheTestCaseWithItsFindingsAndTheDeletingFinding() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        var own = finding("DRAFT-1", LOW);
        session.setFindings("DRAFT-1", List.of(own));
        var deletion = finding("DRAFT-1", MEDIUM, DUPLICATE_COVERAGE, List.of("DRAFT-2"), DELETE_TEST_CASE);

        assertThat(session.delete("DRAFT-1", deletion, DELETED)).isTrue();

        assertThat(session.testCases()).isEmpty();
        assertThat(session.findings()).isEmpty();
        assertThat(session.changedTestCaseIds()).isEmpty();
        assertThat(session.deletedTestCases())
                .isEqualTo(Map.of("DRAFT-1", new DeletedTestCase(testCase("a"), List.of(own), deletion, false)));
    }

    @Test
    void delete_shouldChangeNothing_whenTheDesignHasNoSuchTestCase() {
        var session = new DesignSession("PROJ-1");

        assertThat(session.delete("DRAFT-9", finding("DRAFT-9", MEDIUM), DELETED)).isFalse();
        assertThat(session.deletedTestCases()).isEmpty();
    }

    @Test
    void restoreNamedBy_shouldPutTheNamedDeletedTestCasesBackWithTheFindingsOfTheirLastReview_inTheGapsOrder() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.addDraft(testCase("b"));
        var ownOfB = finding("DRAFT-2", LOW);
        session.setFindings("DRAFT-2", List.of(ownOfB));
        var deletionOfA = finding("DRAFT-1", MEDIUM, DUPLICATE_COVERAGE, List.of(), DELETE_TEST_CASE);
        var deletionOfB = finding("DRAFT-2", MEDIUM, UNNEEDED_TEST_CASE, List.of(), DELETE_TEST_CASE);
        session.delete("DRAFT-1", deletionOfA, DELETED);
        session.delete("DRAFT-2", deletionOfB, DELETED);
        var firstGap = finding(null, CRITICAL, COVERAGE_GAP, List.of("DRAFT-2", "DRAFT-7"), ADD_TEST_CASE);
        var secondGap = finding(null, CRITICAL, COVERAGE_GAP, List.of("DRAFT-1", "DRAFT-2"), ADD_TEST_CASE);

        var restored = session.restoreNamedBy(List.of(firstGap, secondGap));

        assertThat(restored).containsExactly("DRAFT-2", "DRAFT-1");
        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1", "DRAFT-2");
        assertThat(session.findings()).containsEntry("DRAFT-2", List.of(ownOfB, deletionOfB))
                .containsEntry("DRAFT-1", List.of(deletionOfA));
        assertThat(session.changedTestCaseIds()).containsExactlyInAnyOrder("DRAFT-1", "DRAFT-2");
        assertThat(session.deletedTestCases()).isEmpty();
        assertThat(session.changes()).extracting(TestCaseChange::testCaseName, TestCaseChange::change, TestCaseChange::finding)
                .containsExactly(tuple("a", DELETED, deletionOfA.description()), tuple("b", DELETED, deletionOfB.description()),
                        tuple("b", RESTORED, firstGap.description()), tuple("a", RESTORED, secondGap.description()));
    }

    @Test
    void replaceFixed_shouldKeepThePreviousVersionWithItsReviewFindings_andTheKeyOfTheReplacedTestCase() {
        var session = new DesignSession("PROJ-1");
        var testCaseId = session.addDraft(testCase("a", "PROJ-T1"));
        var reviewFinding = finding(testCaseId, MEDIUM);
        session.setFindings(testCaseId, List.of(reviewFinding));
        var fixed = testCase("a fixed");

        session.replaceFixed(testCaseId, fixed);

        assertThat(session.testCases().get(testCaseId)).isEqualTo(fixed.withKey("PROJ-T1"));
        assertThat(session.previousReviews()).isEqualTo(Map.of(testCaseId, new PreviousReview(testCase("a", "PROJ-T1"),
                List.of(reviewFinding))));
        assertThat(session.changedTestCaseIds()).containsExactly(testCaseId);
    }

    @Test
    void recordReview_shouldStoreTheFindings_andConsumeTheReviewOfThePreviousVersion() {
        var session = new DesignSession("PROJ-1");
        var testCaseId = session.addDraft(testCase("a"));
        session.replaceFixed(testCaseId, testCase("a fixed"));
        var reviewFinding = finding(testCaseId, MEDIUM);

        session.recordReview(testCaseId, List.of(reviewFinding));

        assertThat(session.findings()).isEqualTo(Map.of(testCaseId, List.of(reviewFinding)));
        assertThat(session.previousReviews()).isEmpty();
        assertThat(session.changedTestCaseIds()).containsExactly(testCaseId);
    }

    @Test
    void clearChangedTestCaseIds_shouldMarkEveryTestCaseReviewed() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.addDraft(testCase("b"));

        session.clearChangedTestCaseIds();

        assertThat(session.changedTestCaseIds()).isEmpty();
        assertThat(session.testCases()).hasSize(2);
    }

    @Test
    void unknownCriteriaError_shouldNameTheUnknownAndTheKnownCriteriaSorted_orNothingWhenAllAreKnown() {
        var session = new DesignSession("PROJ-1");
        session.setAcceptanceCriteria(List.of(new AcceptanceCriterion("AC-2", "b", ""), new AcceptanceCriterion("AC-1", "a", "")));

        assertThat(session.unknownCriteriaError(List.of("AC-9", "AC-1", "AC-3", "AC-9")))
                .hasValue("Unknown acceptance criteria IDs [AC-3, AC-9]; use only [AC-1, AC-2].");
        assertThat(session.unknownCriteriaError(List.of("AC-2", "AC-1"))).isEmpty();
        assertThat(session.unknownCriteriaError(List.of())).isEmpty();
    }

    @Test
    void replaceFixed_shouldReject_whenTheDesignHasNoSuchTestCase() {
        var session = new DesignSession("PROJ-1");

        assertThatThrownBy(() -> session.replaceFixed("DRAFT-3", testCase("a")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The design of PROJ-1 has no test case DRAFT-3 to replace");
    }

    @Test
    void copy_shouldBeAFullCopy_whichAChangeLeavesTheOriginalUntouchedBy() {
        var session = new DesignSession("PROJ-1");
        session.setStoryId(70);
        session.setStoryContent("{\"key\": \"PROJ-1\"}");
        session.setAttachments(new LinkedHashMap<>(Map.of("a.txt", TextContent.from("x"))));
        session.setAcceptanceCriteria(List.of(new AcceptanceCriterion("AC-1", "t", "")));
        session.setCriteriaDerived(true);
        session.addDraft(testCase("a"));
        session.setFindings("DRAFT-1", List.of(finding("DRAFT-1", MEDIUM)));
        session.setSuiteFindings(List.of(finding(null, CRITICAL, COVERAGE_GAP, List.of("DRAFT-1"), ADD_TEST_CASE)));
        session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of()));
        session.setIteration(2);
        session.setStopReason(DesignStopReason.CONVERGED);

        var copy = session.copy();
        copy.addDraft(testCase("b"));
        copy.delete("DRAFT-1", finding("DRAFT-1", MEDIUM, DUPLICATE_COVERAGE, List.of(), DELETE_TEST_CASE), DELETED);
        copy.restoreNamedBy(List.of());
        copy.dropBlockingFindings(LOW);
        copy.countPublishingAttempt();
        copy.markCreated("DRAFT-2", "PROJ-T2");
        copy.markDone("PROJ-T2", Completion.REVIEW_COMMENT);
        copy.countAddedCommentPart("PROJ-T2");
        copy.recordLabellingFailure(new PublishFailure(Write.LABELLING, "PROJ-T2", new IllegalStateException("down")));
        copy.setIteration(3);

        assertThat(copy.storyId()).hasValue(70);
        assertThat(copy.storyContent()).isEqualTo("{\"key\": \"PROJ-1\"}");
        assertThat(copy.attachments()).isEqualTo(session.attachments()).hasValueSatisfying(attachments -> assertThat(attachments)
                .containsExactly(Map.entry("a.txt", TextContent.from("x"))));
        assertThat(copy.acceptanceCriteria()).isEqualTo(session.acceptanceCriteria());
        assertThat(copy.areCriteriaDerived()).isTrue();
        assertThat(new DesignSession("PROJ-1").areCriteriaDerived()).isFalse();
        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1");
        assertThat(session.findings()).isEqualTo(Map.of("DRAFT-1", List.of(finding("DRAFT-1", MEDIUM))));
        assertThat(session.suiteFindings()).hasSize(1);
        assertThat(session.deletedTestCases()).isEmpty();
        assertThat(session.changedTestCaseIds()).containsExactly("DRAFT-1");
        assertThat(session.createdTestCaseKeys()).isEmpty();
        assertThat(session.isDone("PROJ-T2", Completion.REVIEW_COMMENT)).isFalse();
        assertThat(session.addedCommentParts("PROJ-T2")).isZero();
        assertThat(session.publishingAttempts()).isZero();
        assertThat(session.takeLabellingFailure()).isEmpty();
        assertThat(session.iteration()).isEqualTo(2);
        assertThat(session.addDraft(testCase("c"))).isEqualTo("DRAFT-2");
    }

    @Test
    void copy_shouldKeepWhetherTheExistingTestCasesWereNotUpdated_andTheFailureThatEndedTheDesign() {
        var session = new DesignSession("PROJ-1", true);
        var failure = new IllegalStateException("down");
        session.recordEndingFailure(failure);

        var copy = session.copy();

        assertThat(copy.areExistingTestCasesNotUpdated()).isTrue();
        assertThat(copy.endingFailure()).containsSame(failure);
        assertThat(new DesignSession("PROJ-1").areExistingTestCasesNotUpdated()).isFalse();
        assertThat(new DesignSession("PROJ-1").endingFailure()).isEmpty();
    }

    @Test
    void copy_shouldKeepTheProgressOfTheLoopAndThePublish_whichAChangeOfTheCopyLeavesUntouched() {
        var session = new DesignSession("PROJ-1");
        session.countFix();
        session.setPreviousBlockingCounts(Map.of(HIGH, 3L));
        session.setPreviousReviewWithoutProgress(true);
        session.markClassified();
        session.markPublished();

        var copy = session.copy();
        copy.countFix();
        copy.setPreviousBlockingCounts(Map.of(HIGH, 1L));

        assertThat(copy.fixes()).isEqualTo(2);
        assertThat(copy.previousBlockingCounts()).hasValue(Map.of(HIGH, 1L));
        assertThat(copy.isPreviousReviewWithoutProgress()).isTrue();
        assertThat(copy.isClassified()).isTrue();
        assertThat(copy.isPublished()).isTrue();
        assertThat(session.fixes()).isEqualTo(1);
        assertThat(session.previousBlockingCounts()).hasValue(Map.of(HIGH, 3L));
    }

    @Test
    void newSession_shouldStartWithoutFixesReviewCountClassificationOrPublish() {
        var session = new DesignSession("PROJ-1");

        assertThat(session.fixes()).isZero();
        assertThat(session.previousBlockingCounts()).isEmpty();
        assertThat(session.isPreviousReviewWithoutProgress()).isFalse();
        assertThat(session.isClassified()).isFalse();
        assertThat(session.isPublished()).isFalse();
    }

    @Test
    void copy_shouldKeepThePublishingProgress_whichAChangeOfTheCopyLeavesUntouched() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.countPublishingAttempt();
        session.markCreated("DRAFT-1", "PROJ-T1");
        session.markDone("PROJ-T1", Completion.STEPS);
        session.countAddedCommentPart("PROJ-T1");

        var copy = session.copy();
        copy.markDone("PROJ-T1", Completion.STORY_LINK);
        copy.countAddedCommentPart("PROJ-T1");
        copy.countPublishingAttempt();

        assertThat(copy.createdTestCaseKeys()).containsExactly("PROJ-T1");
        assertThat(copy.isDone("PROJ-T1", Completion.STEPS)).isTrue();
        assertThat(copy.isCreatedInAnEarlierAttempt("PROJ-T1")).isTrue();
        assertThat(copy.publishingStart()).isEqualTo(session.publishingStart()).isPresent();
        assertThat(session.isDone("PROJ-T1", Completion.STORY_LINK)).isFalse();
        assertThat(session.addedCommentParts("PROJ-T1")).isEqualTo(1);
        assertThat(session.publishingAttempts()).isEqualTo(1);
        assertThat(session.isCreatedInAnEarlierAttempt("PROJ-T1")).isFalse();
    }

    @Test
    void isComplete_shouldNeedEveryWriteOfAPublishedTestCase() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.markCreated("DRAFT-1", "PROJ-T1");
        var completions = List.of(Completion.values());

        for (var completion : completions) {
            assertThat(session.isComplete("PROJ-T1")).as("before %s", completion).isFalse();
            session.markDone("PROJ-T1", completion);
        }

        assertThat(session.isComplete("PROJ-T1")).isTrue();
    }

    @Test
    void takeLabellingFailure_shouldGiveTheRecordedFailureOnce() {
        var session = new DesignSession("PROJ-1");
        var failure = new PublishFailure(Write.LABELLING, "PROJ-T1", new IllegalStateException("down"));
        session.recordLabellingFailure(failure);

        assertThat(session.takeLabellingFailure()).containsSame(failure);
        assertThat(session.takeLabellingFailure()).isEmpty();
    }

    @Test
    void markCreated_shouldReplaceTheDraftIdEverywhere_keepingTheOrder() {
        var session = new DesignSession("PROJ-7");
        var first = session.addDraft(testCase("First"));
        var second = session.addDraft(testCase("Second"));
        session.setFindings(first, List.of(finding(first, MEDIUM, EXPECTED_RESULT, List.of(second), MODIFY)));
        session.setSuiteFindings(List.of(finding(second, MEDIUM, EXPECTED_RESULT, List.of(first), MODIFY),
                finding(null, MEDIUM, COVERAGE_GAP, List.of(), ADD_TEST_CASE)));
        session.setDuplicateCheck(first, new DuplicateCheck(List.of()));
        session.setDuplicateCheck(second, new DuplicateCheck(List.of()));

        session.markCreated(first, "PROJ-T1");

        assertThat(session.testCases().sequencedKeySet()).containsExactly("PROJ-T1", "DRAFT-2");
        assertThat(session.testCases().get("PROJ-T1").key()).isEqualTo("PROJ-T1");
        assertThat(session.testCases().get("DRAFT-2").key()).isNull();
        assertThat(session.findings().get("PROJ-T1").getFirst().ownerTestCaseId()).isEqualTo("PROJ-T1");
        assertThat(session.findings().get("PROJ-T1").getFirst().relatedTestCaseIds()).containsExactly("DRAFT-2");
        assertThat(session.suiteFindings()).extracting(ReviewFinding::ownerTestCaseId).containsExactly("DRAFT-2", null);
        assertThat(session.suiteFindings().getFirst().relatedTestCaseIds()).containsExactly("PROJ-T1");
        assertThat(session.duplicateChecks()).containsOnlyKeys("PROJ-T1", "DRAFT-2");
        assertThat(session.changedTestCaseIds()).containsExactlyInAnyOrder("PROJ-T1", "DRAFT-2");
        assertThat(session.isCreated("PROJ-T1")).isTrue();
        assertThat(session.isCreated("DRAFT-2")).isFalse();
    }

    @Test
    void views_shouldNotBeModifiable() {
        var session = new DesignSession("PROJ-1");

        assertThatThrownBy(() -> session.testCases().put("DRAFT-1", testCase("a"))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> session.changedTestCaseIds().add("DRAFT-1")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void refinementNote_shouldBeKeptPerTestCase_copiedApartIntoACopy_andRekeyedWhenItsTestCaseIsCreated() {
        var session = new DesignSession("PROJ-1");
        var draftId = session.addDraft(testCase("a"));
        var note = new TestNote(false);
        session.setRefinementNote(draftId, note);
        var copy = session.copy();
        copy.setRefinementNote(draftId, new TestNote(true));

        session.markCreated(draftId, "PROJ-T1");

        assertThat(session.refinementNote("PROJ-T1")).contains(note);
        assertThat(session.refinementNote(draftId)).isEmpty();
        assertThat(copy.refinementNote(draftId)).contains(new TestNote(true));
    }

    private record TestNote(boolean failed) implements RefinementNote {
        @Override
        public @NotNull String reviewSection() {
            return "section";
        }

        @Override
        public @NotNull String commentLine(@NotNull DesignedTestCase testCase) {
            return "line";
        }

        @Override
        public boolean keptAfterFix(@NotNull DesignedTestCase fixed, @NotNull DesignedTestCase current) {
            return false;
        }
    }

    @Test
    void replaceFixed_shouldDropTheDuplicateCheckOfTheFixedTestCase_soThatTheNextRoundChecksItAgain() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.addDraft(testCase("b"));
        session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of()));
        session.setDuplicateCheck("DRAFT-2", new DuplicateCheck(List.of()));

        session.replaceFixed("DRAFT-1", testCase("a fixed"));

        assertThat(session.duplicateChecks()).containsOnlyKeys("DRAFT-2");
    }

    @Test
    void restoreNamedBy_shouldKeepTheDuplicateCheckOfTheRestoredTestCase_soThatTheNextRoundDoesNotCheckItAgain() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        var check = new DuplicateCheck(List.of(new OverlappingTestCase("PROJ-T8", "Both open the form.", false)));
        session.setDuplicateCheck("DRAFT-1", check);
        session.delete("DRAFT-1", finding("DRAFT-1", CRITICAL, UNNEEDED_TEST_CASE, List.of(), DELETE_TEST_CASE), DELETED);

        session.restoreNamedBy(List.of(finding(null, CRITICAL, COVERAGE_GAP, List.of("DRAFT-1"), ADD_TEST_CASE)));

        assertThat(session.duplicateChecks()).containsEntry("DRAFT-1", check);
    }

    @Test
    void isDeletionForExistingCoverage_shouldHold_onlyForADeletionNamingAnExistingTestCaseThatFullyCoversItsOwner() {
        var session = sessionWithOverlaps();
        var fullDeletion = finding("DRAFT-1", CRITICAL, DUPLICATE_COVERAGE, List.of("PROJ-T9"), DELETE_TEST_CASE);
        var partialDeletion = finding("DRAFT-1", CRITICAL, DUPLICATE_COVERAGE, List.of("PROJ-T8"), DELETE_TEST_CASE);
        var narrowing = finding("DRAFT-1", CRITICAL, DUPLICATE_COVERAGE, List.of("PROJ-T9"), MODIFY);
        var otherOwner = finding("DRAFT-2", CRITICAL, DUPLICATE_COVERAGE, List.of("PROJ-T9"), DELETE_TEST_CASE);

        assertThat(List.of(fullDeletion, partialDeletion, narrowing, otherOwner)).extracting(session::isDeletionForExistingCoverage)
                .containsExactly(true, false, false, false);
    }

    @Test
    void delete_shouldRecordThatAnExistingTestCaseCoversTheDeletedOne_andTheChangeWithItsFinding() {
        var session = sessionWithOverlaps();
        var fullDeletion = finding("DRAFT-1", CRITICAL, DUPLICATE_COVERAGE, List.of("PROJ-T9"), DELETE_TEST_CASE);
        var merge = finding("DRAFT-2", CRITICAL, DUPLICATE_COVERAGE, List.of(), DELETE_TEST_CASE);

        session.delete("DRAFT-1", fullDeletion, DELETED);
        session.delete("DRAFT-2", merge, MERGED);

        assertThat(session.deletedTestCases().get("DRAFT-1").coveredByExisting()).isTrue();
        assertThat(session.deletedTestCases().get("DRAFT-2").coveredByExisting()).isFalse();
        assertThat(session.changes()).containsExactly(new TestCaseChange("a", DELETED, fullDeletion.description()),
                new TestCaseChange("b", MERGED, merge.description()));
    }

    @Test
    void keepOpen_shouldAddTheFindingToItsOwnerTestCase_andRefuseOneWhoseOwnerIsNotInTheDesign() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        var own = finding("DRAFT-1", LOW);
        session.setFindings("DRAFT-1", List.of(own));
        var unapplied = finding("DRAFT-1", CRITICAL, UNNEEDED_TEST_CASE, List.of(), DELETE_TEST_CASE);

        session.keepOpen(unapplied);

        assertThat(session.findings().get("DRAFT-1")).containsExactly(own, unapplied);
        assertThatThrownBy(() -> session.keepOpen(finding("DRAFT-5", CRITICAL)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DRAFT-5");
    }

    @Test
    void blockingCounts_shouldCountTheFindingsOfEachSeverityAtOrAboveTheMinimum() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.setFindings("DRAFT-1", List.of(finding("DRAFT-1", HIGH), finding("DRAFT-1", LOW), finding("DRAFT-1", HIGH)));
        session.setSuiteFindings(List.of(finding("DRAFT-1", CRITICAL), finding("DRAFT-1", MEDIUM)));

        assertThat(session.blockingCounts(HIGH)).containsExactly(entry(HIGH, 2L), entry(CRITICAL, 1L));
        assertThat(new DesignSession("PROJ-1").blockingCounts(LOW)).isEmpty();
    }

    @Test
    void copy_shouldKeepTheChanges_whichAChangeOfTheCopyLeavesUntouched() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.addDraft(testCase("b"));
        session.delete("DRAFT-1", finding("DRAFT-1", CRITICAL, UNNEEDED_TEST_CASE, List.of(), DELETE_TEST_CASE), DELETED);

        var copy = session.copy();
        copy.delete("DRAFT-2", finding("DRAFT-2", CRITICAL, UNNEEDED_TEST_CASE, List.of(), DELETE_TEST_CASE), DELETED);

        assertThat(copy.changes()).hasSize(2);
        assertThat(session.changes()).hasSize(1);
    }

    private static DesignSession sessionWithOverlaps() {
        var session = new DesignSession("PROJ-1");
        session.addDraft(testCase("a"));
        session.addDraft(testCase("b"));
        session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of(new OverlappingTestCase("PROJ-T9", "Both log in.", true),
                new OverlappingTestCase("PROJ-T8", "Both open the form.", false))));
        return session;
    }
}
