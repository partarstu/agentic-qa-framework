// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import jakarta.inject.Provider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.core.clients.testmanagement.ZephyrClient;
import org.quaia.design.DesignPublisher.ReviewComment;
import org.quaia.design.DesignSession.Completion;
import org.quaia.design.DesignSession.DuplicateCheck;
import org.quaia.dto.DesignFixtures.FixedNote;
import org.quaia.design.PublishFailure.Write;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.ReviewFinding;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.DELETED;
import static org.quaia.design.SessionFixtures.savedSession;
import static org.quaia.dto.DesignFixtures.finding;
import static org.quaia.dto.DesignFixtures.testCase;
import static org.quaia.dto.ReviewFinding.FindingAction.ADD_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.MODIFY;
import static org.quaia.dto.ReviewFinding.FindingCategory.COVERAGE_GAP;
import static org.quaia.dto.ReviewFinding.FindingCategory.DUPLICATE_COVERAGE;
import static org.quaia.dto.ReviewFinding.FindingCategory.NAMING;
import static org.quaia.dto.ReviewFinding.FindingCategory.STEP_STRUCTURE;
import static org.quaia.dto.ReviewFinding.FindingCategory.TEST_DATA;
import static org.quaia.dto.ReviewFinding.FindingCategory.WRONG_BEHAVIOUR;
import static org.quaia.dto.ReviewFinding.FindingSeverity.CRITICAL;
import static org.quaia.dto.ReviewFinding.FindingSeverity.HIGH;
import static org.quaia.dto.ReviewFinding.FindingSeverity.LOW;
import static org.quaia.dto.ReviewFinding.FindingSeverity.MEDIUM;

@ExtendWith(MockitoExtension.class)
class DesignPublisherTest {
    private static final List<AcceptanceCriterion> CRITERIA = List.of(new AcceptanceCriterion("AC-1", "Criterion 1", ""),
            new AcceptanceCriterion("AC-2", "Criterion 2", ""), new AcceptanceCriterion("AC-3", "Criterion 3:\n- nested item", ""));
    private static final TestStep STEP = new TestStep("Open", List.of("user: a", "password: b"), "Opened");

    @Mock
    private ZephyrClient client;
    private DesignPublisher publisher;

    @BeforeEach
    void setUp() {
        Provider<TestManagementClient> provider = () -> client;
        publisher = new DesignPublisher(provider);
        lenient().when(client.reviewCommentParts(anyString())).thenAnswer(invocation -> List.of(invocation.getArgument(0, String.class)));
    }

    @Test
    void save_shouldCreateEachDraftInOrderWithItsStepsAndStoryLink_andReplaceItsIdEverywhere() {
        var session = steppedSession("First", "Second");
        var first = "DRAFT-1";
        var second = "DRAFT-2";
        session.setFindings(first, List.of(finding(first, MEDIUM, NAMING, List.of(second), MODIFY)));
        when(client.createTestCase(newTestCase("First"), "PROJ")).thenReturn(Optional.of("PROJ-T1"));
        when(client.createTestCase(newTestCase("Second"), "PROJ")).thenReturn(Optional.of("PROJ-T2"));

        publisher.save(session);

        var order = inOrder(client);
        order.verify(client).createTestCase(newTestCase("First"), "PROJ");
        order.verify(client).addSteps("PROJ-T1", List.of(STEP));
        order.verify(client).linkStory("PROJ-T1", 70);
        order.verify(client).createTestCase(newTestCase("Second"), "PROJ");
        order.verify(client).addSteps("PROJ-T2", List.of(STEP));
        order.verify(client).linkStory("PROJ-T2", 70);
        assertThat(session.testCases().sequencedKeySet()).containsExactly("PROJ-T1", "PROJ-T2");
        assertThat(session.testCases().values()).extracting(DesignedTestCase::key).containsExactly("PROJ-T1", "PROJ-T2");
        assertThat(session.findings().get("PROJ-T1").getFirst().relatedTestCaseIds()).containsExactly("PROJ-T2");
        assertThat(session.changedTestCaseIds()).containsExactlyInAnyOrder("PROJ-T1", "PROJ-T2");
        assertThat(session.createdTestCaseKeys()).containsExactly("PROJ-T1", "PROJ-T2");
    }

    @Test
    void save_shouldPassTheNameObjectiveAndPreconditions_andGiveTheStepsAfterwards() {
        var session = steppedSession();
        var step = new TestStep("Open", List.of("user: a"), "Opened");
        session.addDraft(new DesignedTestCase(null, List.of(), "Login", "Objective", "c", "Pre", List.of(step), "PROJ-7", List.of("AC-1")));
        when(client.createTestCase(any(), anyString())).thenReturn(Optional.of("PROJ-T1"));

        publisher.save(session);

        verify(client).createTestCase(new NewTestCase("Login", "Objective\n\nAC-1: Criterion 1", "Pre"), "PROJ");
        verify(client).addSteps("PROJ-T1", List.of(step));
    }

    @Test
    void save_shouldSendNoSteps_whenTheTestCaseHasNone_andStillLinkTheStory() {
        var session = steppedSession();
        session.addDraft(testCase("First"));
        when(client.createTestCase(any(), anyString())).thenReturn(Optional.of("PROJ-T1"));

        publisher.save(session);

        verify(client, never()).addSteps(anyString(), anyList());
        verify(client).linkStory("PROJ-T1", 70);
        assertThat(session.isDone("PROJ-T1", Completion.STEPS)).isTrue();
    }

    @Test
    void objectiveOf_shouldEndWithEveryVerifiedCriterionInTheTestCasesOrder_eachOnALineWithItsIdAndText() {
        var session = new DesignSession("PROJ-7");
        session.setAcceptanceCriteria(CRITERIA);

        var testCase = verifying("Ambiguous: 'soon'; tested as: within 1 s. Opens it.", "AC-3", "AC-1");

        var objective = DesignPublisher.objectiveOf(session, testCase);

        assertThat(objective).isEqualTo("""
                Ambiguous: 'soon'; tested as: within 1 s. Opens it.

                AC-3: Criterion 3:
                - nested item
                AC-1: Criterion 1""");
    }

    @Test
    void objectiveOf_shouldIntroduceEveryCriterionAsDerived_whenTheStoryHasNoCriteriaList() {
        var session = new DesignSession("PROJ-7");
        session.setAcceptanceCriteria(CRITERIA);
        session.setCriteriaDerived(true);

        assertThat(DesignPublisher.objectiveOf(session, verifying("Opens it.", "AC-1", "AC-2"))).isEqualTo("""
                Opens it.

                Derived acceptance criterion AC-1: Criterion 1
                Derived acceptance criterion AC-2: Criterion 2""");
    }

    @Test
    void objectiveOf_shouldBeTheSummaryAlone_whenTheTestCaseVerifiesNoCriterion() {
        var session = new DesignSession("PROJ-7");
        session.setAcceptanceCriteria(CRITERIA);

        assertThat(DesignPublisher.objectiveOf(session, verifying("Opens it."))).isEqualTo("Opens it.");
    }

    @Test
    void objectiveOf_shouldKeepTheCriteriaText_whenTheObjectiveHasExactlyTheLongestLength() {
        var session = new DesignSession("PROJ-7");
        session.setAcceptanceCriteria(CRITERIA);
        var criteria = "\n\nAC-1: Criterion 1\nAC-2: Criterion 2";
        var summary = "s".repeat(DesignPublisher.OBJECTIVE_LIMIT - criteria.length());

        var objective = DesignPublisher.objectiveOf(session, verifying(summary, "AC-1", "AC-2"));

        assertThat(objective).hasSize(32_767).isEqualTo(summary + criteria);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void objectiveOf_shouldKeepOnlyTheCriteriaIdsAndTheNoteOnTheirText_whenItWouldBeOneCharacterTooLong(boolean areDerived) {
        var session = new DesignSession("PROJ-7");
        session.setAcceptanceCriteria(CRITERIA);
        session.setCriteriaDerived(areDerived);
        var introduction = areDerived ? "Derived acceptance criterion " : "";
        var criteria = "\n\n%sAC-1: Criterion 1\n%sAC-2: Criterion 2".formatted(introduction, introduction);
        var summary = "s".repeat(DesignPublisher.OBJECTIVE_LIMIT - criteria.length() + 1);

        var objective = DesignPublisher.objectiveOf(session, verifying(summary, "AC-1", "AC-2"));

        assertThat(objective).isEqualTo(summary + "\n\nAC-1, AC-2\nCriteria text left out: see PROJ-7.");
    }

    @Test
    void save_shouldFailWithoutAnyRequest_whenTheStoryIdIsMissing() {
        var session = new DesignSession("PROJ-7");
        session.addDraft(testCase("First"));

        assertThatThrownBy(() -> publisher.save(session))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The design of PROJ-7 has no story to link its test cases to");
        verifyNoInteractions(client);
    }

    @Test
    void save_shouldCompleteATestCaseCreatedInAnEarlierAttempt_inPlace_withoutASecondCopy() {
        var session = steppedSession("First", "Second");
        when(client.createTestCase(newTestCase("First"), "PROJ")).thenReturn(Optional.of("PROJ-T1"));
        when(client.createTestCase(newTestCase("Second"), "PROJ")).thenReturn(Optional.of("PROJ-T2"));
        doThrow(new IllegalStateException("down")).doNothing().when(client).addSteps("PROJ-T1", List.of(STEP));

        assertThatThrownBy(() -> publisher.save(session)).isInstanceOfSatisfying(PublishFailure.class, failure -> {
            assertThat(failure.write()).isEqualTo(Write.SAVING);
            assertThat(failure.testCase()).isEqualTo("PROJ-T1");
        }).hasMessage("saving the test case PROJ-T1 failed: down");
        assertThat(session.createdTestCaseKeys()).containsExactly("PROJ-T1");
        session.countPublishingAttempt();
        publisher.save(session);

        verify(client, times(1)).createTestCase(newTestCase("First"), "PROJ");
        verify(client, times(2)).addSteps("PROJ-T1", List.of(STEP));
        verify(client, times(1)).linkStory("PROJ-T1", 70);
        assertThat(session.testCases().sequencedKeySet()).containsExactly("PROJ-T1", "PROJ-T2");
    }

    @Test
    void save_shouldNameTheWriteCompleting_whenTheStepsOfATestCaseCreatedInAnEarlierAttemptFail() {
        var session = steppedSession("First");
        when(client.createTestCase(any(), anyString())).thenReturn(Optional.of("PROJ-T1"));
        doThrow(new IllegalStateException("down")).when(client).addSteps(anyString(), anyList());

        assertThatThrownBy(() -> publisher.save(session)).hasMessage("saving the test case PROJ-T1 failed: down");
        session.countPublishingAttempt();

        assertThatThrownBy(() -> publisher.save(session))
                .isInstanceOfSatisfying(PublishFailure.class, failure -> assertThat(failure.write()).isEqualTo(Write.COMPLETING))
                .hasMessage("completing the test case PROJ-T1 failed: down");
        verify(client, times(1)).createTestCase(any(), anyString());
    }

    @Test
    void save_shouldLinkTheStoryAgain_withoutTheStepsAgain_whenTheLinkFailed() {
        var session = steppedSession("First");
        when(client.createTestCase(any(), anyString())).thenReturn(Optional.of("PROJ-T1"));
        doThrow(new IllegalStateException("down")).doNothing().when(client).linkStory("PROJ-T1", 70);

        assertThatThrownBy(() -> publisher.save(session)).hasMessage("linking the test case PROJ-T1 to the story failed: down");
        publisher.save(session);

        verify(client, times(1)).addSteps("PROJ-T1", List.of(STEP));
        verify(client, times(2)).linkStory("PROJ-T1", 70);
        assertThat(session.isDone("PROJ-T1", Completion.STORY_LINK)).isTrue();
    }

    @Test
    void save_shouldFailNamingTheTestCaseByItsName_whenItIsCreatedWithoutAKey() {
        var session = steppedSession("First");
        when(client.createTestCase(any(), anyString())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> publisher.save(session)).isInstanceOf(PublishFailure.class)
                .hasMessage("saving the test case First failed: The test management system created the test case without a key");
        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1");
        assertThat(session.createdTestCaseKeys()).isEmpty();
    }

    @Test
    void updateCoveringTestCases_shouldLinkTheCoveringTestCase_andCommentItOnce_listingTheDeletedTestCasesItCovers() {
        var session = sessionWithDeletionsCoveredBy("TC-8", "First", "Second");
        when(client.fetchLinkedIssueIds("TC-8")).thenReturn(List.of(1L));

        publisher.updateCoveringTestCases(session);
        publisher.updateCoveringTestCases(session);

        verify(client, times(1)).linkStory("TC-8", 70);
        var comment = ArgumentCaptor.forClass(String.class);
        verify(client, times(1)).addReviewComment(eq("TC-8"), comment.capture());
        assertThat(comment.getValue()).matches(Pattern.compile("""
                \\*\\*Duplicate coverage found by the test case design of PROJ-7 \\(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} UTC\\)\\*\\*
                These test cases were designed for PROJ-7 but not created, because this test case fully covers them:

                - \\*\\*First\\*\\*
                  Both verify: First and TC-8 check the same
                  - AC-1: Criterion 1
                - \\*\\*Second\\*\\*
                  Both verify: Second and TC-8 check the same
                  - AC-1: Criterion 1""", Pattern.DOTALL));
        verify(client, never()).changeStatus(anyString(), anyString(), anyString());
        verify(client, never()).addLabels(anyString(), anyList());
    }

    @Test
    void updateCoveringTestCases_shouldNotLinkACoveringTestCaseThatIsLinkedToTheStoryAlready() {
        var session = sessionWithDeletionsCoveredBy("TC-8", "First");
        when(client.fetchLinkedIssueIds("TC-8")).thenReturn(List.of(70L));

        publisher.updateCoveringTestCases(session);

        verify(client, never()).linkStory(anyString(), anyLong());
        verify(client).addReviewComment(eq("TC-8"), anyString());
    }

    @Test
    void updateCoveringTestCases_shouldDoNothing_whenNoDeletedTestCaseIsCoveredByAnExistingOne() {
        var session = new DesignSession("PROJ-7");
        session.setStoryId(70);
        session.addDraft(testCase("First"));
        session.delete("DRAFT-1", finding("DRAFT-1", CRITICAL, DUPLICATE_COVERAGE, List.of(), DELETE_TEST_CASE), DELETED);

        publisher.updateCoveringTestCases(session);

        verifyNoInteractions(client);
    }

    @Test
    void publishReviews_shouldCommentThenSetTheStatusOfEachTestCase_inTheDesignsOrder_onlyOnce() {
        var session = savedSession();

        publisher.publishReviews(session);
        publisher.publishReviews(session);

        var order = inOrder(client);
        order.verify(client).addReviewComment("PROJ-T1", ReviewComment.render(session, "PROJ-T1"));
        order.verify(client).changeStatus("PROJ", "PROJ-T1", "Review Complete");
        order.verify(client).addReviewComment("PROJ-T2", ReviewComment.render(session, "PROJ-T2"));
        order.verify(client).changeStatus("PROJ", "PROJ-T2", "Review Complete");
        verify(client, times(2)).addReviewComment(anyString(), anyString());
        verify(client, times(2)).changeStatus(anyString(), anyString(), anyString());
    }

    @Test
    void publishReviews_shouldContinueAPartlyAddedCommentAfterItsLastAddedPart() {
        var session = savedSession();
        when(client.reviewCommentParts(anyString())).thenReturn(List.of("part 1", "part 2"));
        lenient().doThrow(new IllegalStateException("down")).doNothing().when(client).addReviewComment("PROJ-T1", "part 2");

        assertThatThrownBy(() -> publisher.publishReviews(session))
                .isInstanceOfSatisfying(PublishFailure.class, failure -> assertThat(failure.write()).isEqualTo(Write.COMMENTING))
                .hasMessage("commenting the test case PROJ-T1 failed: down");
        publisher.publishReviews(session);

        verify(client, times(1)).addReviewComment("PROJ-T1", "part 1");
        verify(client, times(2)).addReviewComment("PROJ-T1", "part 2");
        verify(client, times(1)).changeStatus("PROJ", "PROJ-T1", "Review Complete");
    }

    @Test
    void publishReviews_shouldNotCommentAgain_whenOnlyTheStatusFailed() {
        var session = savedSession();
        doThrow(new IllegalStateException("down")).doNothing().when(client).changeStatus("PROJ", "PROJ-T1", "Review Complete");

        assertThatThrownBy(() -> publisher.publishReviews(session)).hasMessage("setting the status of the test case PROJ-T1 failed: down");
        publisher.publishReviews(session);

        verify(client, times(1)).addReviewComment(eq("PROJ-T1"), anyString());
        verify(client, times(2)).changeStatus("PROJ", "PROJ-T1", "Review Complete");
    }

    @Test
    void failureReport_shouldNameTheFailedWriteTheAttemptsAndTheSavedTestCases_markingTheIncompleteOnes() {
        var session = savedSession();
        Stream.of(Completion.LABELS, Completion.REVIEW_COMMENT, Completion.STATUS).forEach(done -> session.markDone("PROJ-T1", done));
        var failure = new PublishFailure(Write.SETTING_STATUS, "PROJ-T2", new IllegalStateException("down"));

        assertThat(DesignPublisher.failureReport(session, failure)).isEqualTo("Publishing the test cases of PROJ-7 failed: setting the "
                + "status of the test case PROJ-T2 failed: down. Publishing attempts: 1. Test cases saved so far: PROJ-T1, PROJ-T2 "
                + "(incomplete).");
    }

    @Test
    void failureReport_shouldSaySo_whenNoTestCaseIsSavedYet() {
        var session = new DesignSession("PROJ-7");
        session.countPublishingAttempt();

        assertThat(DesignPublisher.failureReport(session, new PublishFailure(Write.SAVING, "First", new IllegalStateException("down"))))
                .endsWith("Publishing attempts: 1. Test cases saved so far: none.");
    }

    private static DesignSession steppedSession(String... names) {
        var session = new DesignSession("PROJ-7");
        session.setStoryId(70);
        session.setAcceptanceCriteria(CRITERIA);
        session.countPublishingAttempt();
        Stream.of(names).forEach(name -> session.addDraft(stepped(name)));
        return session;
    }

    // The test cases of the names, each deleted because the existing test case fully covers it.
    private static DesignSession sessionWithDeletionsCoveredBy(String existingKey, String... names) {
        var session = new DesignSession("PROJ-7");
        session.setStoryId(70);
        session.setAcceptanceCriteria(CRITERIA);
        session.countPublishingAttempt();
        for (var name : names) {
            var draftId = session.addDraft(testCase(name));
            var overlap = new OverlappingTestCase(existingKey, "%s and %s check the same".formatted(name, existingKey), true);
            session.setDuplicateCheck(draftId, new DuplicateCheck(List.of(overlap)));
            session.delete(draftId, finding(draftId, CRITICAL, DUPLICATE_COVERAGE, List.of(existingKey), DELETE_TEST_CASE), DELETED);
        }
        return session;
    }

    private static DesignedTestCase stepped(String name) {
        return new DesignedTestCase(null, List.of(), name, "s", "", null, List.of(STEP), "P-1", List.of("AC-1"));
    }

    private static NewTestCase newTestCase(String name) {
        return new NewTestCase(name, "s\n\nAC-1: Criterion 1", null);
    }

    private static DesignedTestCase verifying(String summary, String... criterionIds) {
        return new DesignedTestCase(null, List.of(), "Name", summary, "", null, List.of(), "PROJ-7", List.of(criterionIds));
    }

    @Nested
    class ReviewCommentTests {
        private static final String NO_DUPLICATES = "**Duplicate check**\nNo duplicate test cases found.";

        @Test
        void render_shouldHoldTheHeaderTheFindingsBySeverityAndTheDuplicateCheck() {
            var session = savedSession();
            session.setStopReason(DesignStopReason.ITERATION_LIMIT);
            session.setFindings("PROJ-T1", List.of(finding("PROJ-T1", LOW, NAMING, List.of(), MODIFY), finding("PROJ-T1", HIGH)));
            session.setFindings("PROJ-T2", List.of(finding("PROJ-T2", CRITICAL, DUPLICATE_COVERAGE, List.of(), MODIFY)));
            session.setSuiteFindings(List.of(finding("PROJ-T1", CRITICAL, COVERAGE_GAP, List.of("PROJ-T2"), MODIFY)));

            var comment = ReviewComment.render(session, "PROJ-T1");

            assertThat(comment).isEqualTo("""
                    **Test case review**
                    Review iterations: 2, stop reason: iteration limit.

                    - **[CRITICAL] coverage gap**: coverage gap problem
                      Suggested fix: fix coverage gap
                      Related test cases: PROJ-T2
                    - **[HIGH] expected result**: expected result problem
                      Suggested fix: fix expected result
                    - **[LOW] naming**: naming problem
                      Suggested fix: fix naming

                    %s""".formatted(NO_DUPLICATES));
            assertThat(comment).doesNotContain("duplicate coverage");
        }

        @Test
        void render_shouldSayInTheDuplicateCheckThatTheExistingTestCasesWereNotUpdated_onlyWhenTheyWereNot() {
            var notUpdated = new DesignSession("PROJ-7", true);
            notUpdated.addDraft(testCase("First"));
            notUpdated.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of()));

            assertThat(ReviewComment.render(notUpdated, "DRAFT-1")).endsWith("%s\n%s".formatted(NO_DUPLICATES,
                    ReviewComment.EXISTING_TEST_CASES_NOT_UPDATED));
            assertThat(ReviewComment.render(savedSession(), "PROJ-T1")).doesNotContain(ReviewComment.EXISTING_TEST_CASES_NOT_UPDATED);
        }

        @Test
        void render_shouldKeepTheReviewOrderOfFindingsOfTheSameSeverity() {
            var session = savedSession();
            session.setFindings("PROJ-T1", List.of(finding("PROJ-T1", MEDIUM, TEST_DATA, List.of(), MODIFY),
                    finding("PROJ-T1", HIGH, WRONG_BEHAVIOUR, List.of(), MODIFY),
                    finding("PROJ-T1", MEDIUM, STEP_STRUCTURE, List.of(), MODIFY)));

            var comment = ReviewComment.render(session, "PROJ-T1");

            assertThat(comment.indexOf("[HIGH] wrong behaviour")).isLessThan(comment.indexOf("[MEDIUM] test data"));
            assertThat(comment.indexOf("[MEDIUM] test data")).isLessThan(comment.indexOf("[MEDIUM] step structure"));
        }

        @Test
        void render_shouldKeepTheTextTheModelWrote_forTheTestManagementSystemToConvert() {
            var session = savedSession();
            session.setFindings("PROJ-T1", List.of(new ReviewFinding("PROJ-T1", MODIFY, MEDIUM, NAMING.name(), "a <b>", "b & c",
                    "<AC-1>", List.of("<i>"))));

            var comment = ReviewComment.render(session, "PROJ-T1");

            assertThat(comment).contains("""
                    - **[MEDIUM] naming** (<AC-1>): a <b>
                      Suggested fix: b & c
                      Related test cases: <i>""");
        }

        @Test
        void render_shouldNameARelatedTestCaseTheReviewDeletedByItsName_sinceItHasNoKey() {
            var session = savedSession();
            var deleted = session.addDraft(testCase("Merged away"));
            session.delete(deleted, finding(deleted, HIGH, DUPLICATE_COVERAGE, List.of("PROJ-T1"), DELETE_TEST_CASE), DELETED);
            session.setFindings("PROJ-T1", List.of(finding("PROJ-T1", MEDIUM, DUPLICATE_COVERAGE, List.of(deleted, "PROJ-T2"), MODIFY)));

            assertThat(ReviewComment.render(session, "PROJ-T1")).contains("Related test cases: \"Merged away\", PROJ-T2")
                    .doesNotContain(deleted);
        }

        @Test
        void render_shouldShowAFindingOfAFurtherCategoryAsTheReviewWroteIt() {
            var session = savedSession();
            session.setFindings("PROJ-T1", List.of(new ReviewFinding("PROJ-T1", MODIFY, MEDIUM, "FURTHER_KIND",
                    "Step S1 has the wrong wording.", "Take over the given wording.", "", List.of())));

            var comment = ReviewComment.render(session, "PROJ-T1");

            assertThat(comment).contains("""
                    - **[MEDIUM] further kind**: Step S1 has the wrong wording.
                      Suggested fix: Take over the given wording.""");
        }

        @Test
        void render_shouldNameTheCriterion_onlyWhenTheFindingHasOne() {
            var session = savedSession();
            session.setFindings("PROJ-T1", List.of(new ReviewFinding("PROJ-T1", MODIFY, MEDIUM, TEST_DATA.name(), "d", "f", "", List.of()),
                    new ReviewFinding("PROJ-T1", MODIFY, LOW, NAMING.name(), "d", "f", "AC-2", List.of())));

            var comment = ReviewComment.render(session, "PROJ-T1");

            assertThat(comment).contains("**[MEDIUM] test data**: d").contains("**[LOW] naming** (AC-2): d");
        }

        @Test
        void render_shouldSaySo_whenThereAreNoFindingsAndNoStopReason() {
            var comment = ReviewComment.render(savedSession(), "PROJ-T2");

            assertThat(comment).isEqualTo("**Test case review**\nReview iterations: 2.\n\nNo findings.\n\n%s".formatted(NO_DUPLICATES));
        }

        @Test
        void render_shouldAddTheCommentLineOfTheLatestRework_rightAfterTheReviewIterations() {
            var session = savedSession();
            session.setRefinementNote("PROJ-T2", new FixedNote(false, "section", "Reworked: yes."));

            assertThat(ReviewComment.render(session, "PROJ-T2")).startsWith("**Test case review**\nReview iterations: 2.\nReworked: yes.\n\n");
        }

        @Test
        void render_shouldShowTheTestSetFindingsOwnedByNoTestCase_inEveryComment() {
            var session = savedSession();
            session.setSuiteFindings(List.of(finding(null, HIGH, COVERAGE_GAP, List.of(), ADD_TEST_CASE)));

            for (var key : List.of("PROJ-T1", "PROJ-T2")) {
                assertThat(ReviewComment.render(session, key)).isEqualTo("""
                        **Test case review**
                        Review iterations: 2.

                        No findings.

                        **Open findings of the test set**
                        - **[HIGH] coverage gap**: coverage gap problem
                          Suggested fix: fix coverage gap

                        %s""".formatted(NO_DUPLICATES));
            }
        }

        @Test
        void render_shouldEndWithTheDuplicateCheckOfTheTestCase() {
            var session = savedSession();
            var check = new DuplicateCheck(List.of(new OverlappingTestCase("TC-8", "Same logout", true)));
            session.setDuplicateCheck("PROJ-T1", check);

            assertThat(ReviewComment.render(session, "PROJ-T1")).endsWith(ReviewComment.renderDuplicateCheck(check));
        }

        @Test
        void render_shouldFail_whenTheTestCaseHasNoDuplicateCheck() {
            var session = savedSession();

            assertThatThrownBy(() -> ReviewComment.render(session, "PROJ-T9"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("The test case PROJ-T9 of PROJ-7 has no duplicate check");
        }

        @Test
        void renderDuplicateCheck_shouldSaySo_whenThereAreNoDuplicates() {
            assertThat(ReviewComment.renderDuplicateCheck(new DuplicateCheck(List.of()))).isEqualTo(NO_DUPLICATES);
        }

        @Test
        void renderDuplicateCheck_shouldListFullAndPartialOverlapsSeparately() {
            var check = new DuplicateCheck(List.of(new OverlappingTestCase("TC-7", "Both check login", false),
                    new OverlappingTestCase("TC-8", "Same logout", true), new OverlappingTestCase("TC-9", "Same reset", false)));

            assertThat(ReviewComment.renderDuplicateCheck(check)).isEqualTo("""
                    **Duplicate check**

                    Fully covered by:
                    - **TC-8**: Same logout

                    Partially overlapping with:
                    - **TC-7**: Both check login
                    - **TC-9**: Same reset""");
        }

        @ParameterizedTest
        @CsvSource({"true,Fully covered by:", "false,Partially overlapping with:"})
        void renderDuplicateCheck_shouldShowOnlyTheSubSectionWhichHasOverlaps(boolean fullyCovers, String title) {
            var check = new DuplicateCheck(List.of(new OverlappingTestCase("TC-7", "Same login", fullyCovers)));

            assertThat(ReviewComment.renderDuplicateCheck(check))
                    .isEqualTo("**Duplicate check**\n\n%s\n- **TC-7**: Same login".formatted(title));
        }
    }
}
