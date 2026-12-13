// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.review;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.AgentScript;
import org.quaia.agents.DuplicateJudgeAgent;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.agents.DuplicateJudgeAgent.TestCaseDuplicateJudgement;
import org.quaia.agents.TestCaseReviewAgent;
import org.quaia.agents.TestCaseReviewAgent.TestCaseReviewFeedback;
import org.quaia.agents.TestSuiteReviewAgent;
import org.quaia.agents.TestSuiteReviewAgent.TestSuiteReview;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.utils.JsonMappers;
import org.quaia.design.DesignSession;
import org.quaia.design.DesignSession.DuplicateCheck;
import org.quaia.dto.DesignFixtures.FixedNote;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.ReviewFinding;
import org.quaia.dto.ReviewFinding.FindingAction;
import org.quaia.generation.StoryContext;
import org.quaia.review.TestCaseReviewer.DuplicateCheckException;
import org.quaia.review.TestCaseReviewer.ReviewAgents;
import org.quaia.review.TestCaseReviewer.ReviewResultTool;
import org.quaia.review.TestCaseReviewer.SuiteReviewValidation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.DELETED;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.dto.ReviewFinding.FindingAction.ADD_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.MODIFY;
import static org.quaia.dto.ReviewFinding.FindingAction.REMOVE_DUPLICATE_STEPS;
import static org.quaia.dto.ReviewFinding.FindingCategory.COVERAGE_GAP;
import static org.quaia.dto.ReviewFinding.FindingSeverity.HIGH;

@ExtendWith(MockitoExtension.class)
class TestCaseReviewerTest {
    private static final List<AcceptanceCriterion> CRITERIA =
            List.of(new AcceptanceCriterion("AC-1", "Criterion 1", ""), new AcceptanceCriterion("AC-2", "Criterion 2", ""));
    private static final String STORY_PART = "## Jira issue content\nStory content";
    private static final FixedNote NOTE = new FixedNote(false, "## Rework\nThe rework of the test case", "line");

    @Mock
    private JiraRestClient jira;
    @Mock
    private VectorSearch vectorSearch;
    @Mock
    private TestCaseDesignAgentConfig config;

    private final BudgetManager budgetManager = spy(new BudgetManager(new AgentConfig()));
    private final TestCaseReviewAgent reviewAgent = mock(TestCaseReviewAgent.class, CALLS_REAL_METHODS);
    private final TestSuiteReviewAgent suiteAgent = mock(TestSuiteReviewAgent.class, CALLS_REAL_METHODS);
    private final DuplicateJudgeAgent judgeAgent = mock(DuplicateJudgeAgent.class, CALLS_REAL_METHODS);
    private final AgentScript review = new AgentScript();
    private final AgentScript suiteReview = new AgentScript();
    private final AgentScript judge = new AgentScript();

    @BeforeEach
    void setUp() {
        lenient().doAnswer(invocation -> review.answer(invocation.getArgument(0))).when(reviewAgent).review(anyList());
        lenient().doAnswer(invocation -> suiteReview.answer(invocation.getArgument(0))).when(suiteAgent).review(anyList());
        lenient().doAnswer(invocation -> judge.answer(invocation.getArgument(0))).when(judgeAgent).judge(anyList());
        lenient().when(config.qdrant()).thenReturn(new QdrantSettings(null, Optional.empty(), null, null, null, null, null, "test_cases",
                0));
        lenient().when(config.getTestCaseDuplicateMaxCandidates()).thenReturn(5);
        lenient().when(config.getTestCaseDuplicateMinScore()).thenReturn(0.8);
        lenient().when(vectorSearch.search(any())).thenReturn(List.of());
    }

    @Test
    void reviewChanged_shouldReviewOnlyTheChangedTestCasesAsTextAfterTheStoryContext() {
        var session = drafts("First", "Second", "Third");
        markOnlyChanged(session, "DRAFT-2");
        review.returning(new TestCaseReviewFeedback("An attachment was unreadable", List.of()));

        var logged = loggedMessagesOf(TestCaseReviewer.class, () -> reviewer().reviewChanged(session));

        assertThat(logged).contains("Reviewing 1 new or changed test case(s).",
                "Review of test case 'DRAFT-2' reported: An attachment was unreadable");
        var message = texts(review.lastMessage());
        assertThat(review.messages()).hasSize(1);
        assertThat(message).hasSize(3);
        assertThat(message.getFirst()).isEqualTo(STORY_PART);
        assertThat(message.get(1)).startsWith("## Acceptance criteria\n").contains("\"id\":\"AC-2\"");
        assertThat(message.get(2)).startsWith("## Test case under review (ID DRAFT-2)\nName: Second\n")
                .endsWith("Acceptance criteria: AC-1").doesNotContain("\"summary\"");
        assertThat(String.join("", message)).doesNotContain("First", "Third");
        assertThat(session.findings()).containsExactly(Map.entry("DRAFT-2", List.of()));
        assertThat(session.changedTestCaseIds()).isEmpty();
    }

    @Test
    void reviewChanged_shouldVerifyAFixedTestCaseAgainstItsPreviousReview_whichItConsumes() {
        var session = drafts("First", "Second");
        var previousFinding = finding("DRAFT-1", MODIFY, "AC-1");
        session.setFindings("DRAFT-1", List.of(previousFinding));
        session.replaceFixed("DRAFT-1", testCase("First fixed"));
        review.returning(feedback(), feedback());

        reviewer().reviewChanged(session);

        var messages = review.messages().stream().map(TestCaseReviewerTest::texts).toList();
        var fixed = messages.stream().filter(message -> message.get(2).contains("(ID DRAFT-1)")).findFirst().orElseThrow();
        var added = messages.stream().filter(message -> message.get(2).contains("(ID DRAFT-2)")).findFirst().orElseThrow();
        assertThat(fixed).hasSize(5);
        assertThat(fixed.get(2)).contains("Name: First fixed");
        assertThat(fixed.get(3)).startsWith("## Previous version of the test case under review\nName: First\n");
        assertThat(fixed.get(4)).isEqualTo("## Findings of the review of the previous version\n%s"
                .formatted(JsonMappers.toJson(List.of(previousFinding))));
        assertThat(added).hasSize(3);
        assertThat(session.previousReviews()).isEmpty();
    }

    @Test
    void reviewChanged_shouldRunTheFirstReviewAlone_andTheOthersTogether() {
        var session = drafts("First", "Second", "Third");
        var events = Collections.synchronizedList(new ArrayList<String>());
        var othersStarted = new CountDownLatch(2);
        review.respondingWith(message -> {
            var testCaseId = texts(message).get(2).split("\\(ID ")[1].split("\\)")[0];
            events.add("start %s".formatted(testCaseId));
            if (!testCaseId.equals("DRAFT-1")) {
                othersStarted.countDown();
                awaitOrFail(othersStarted);
            }
            events.add("end %s".formatted(testCaseId));
            return feedback();
        });

        reviewer().reviewChanged(session);

        assertThat(events.subList(0, 2)).containsExactly("start DRAFT-1", "end DRAFT-1");
        assertThat(events.subList(2, 4)).containsExactlyInAnyOrder("start DRAFT-2", "start DRAFT-3");
        assertThat(session.findings()).containsOnlyKeys("DRAFT-1", "DRAFT-2", "DRAFT-3");
    }

    @Test
    void reviewChanged_shouldDownloadTheAttachmentsOncePerSession() {
        when(jira.attachments("PROJ-1")).thenReturn(new LinkedHashMap<>());
        var session = new DesignSession("PROJ-1");
        session.setStoryContent("Story content");
        session.setAcceptanceCriteria(CRITERIA);
        session.addDraft(testCase("First"));
        review.returning(feedback(), feedback());
        var reviewer = reviewer();

        reviewer.reviewChanged(session);
        session.replaceFixed("DRAFT-1", testCase("First fixed"));
        reviewer.reviewChanged(session);

        verify(jira, times(1)).attachments("PROJ-1");
        assertThat(review.messages()).hasSize(2);
    }

    @Test
    void reviewAndJudgeRuns_shouldRunInTheDesignTask_soThatTheyShareItsBudget() {
        budgetManager.beginTask("design-1");
        var session = drafts("First", "Second");
        var taskIds = new CopyOnWriteArrayList<String>();
        review.respondingWith(_ -> {
            taskIds.add(budgetManager.activeTaskId());
            return feedback();
        });
        judge.respondingWith(_ -> {
            taskIds.add(budgetManager.activeTaskId());
            return new TestCaseDuplicateJudgement(null, List.of());
        });
        when(vectorSearch.search(any())).thenReturn(List.of(hit("PROJ-T9", "nine")));
        var reviewer = reviewer();

        reviewer.reviewChanged(session);
        reviewer.checkDuplicates(session);

        assertThat(taskIds).hasSize(4).containsOnly("design-1");
    }

    @Test
    void reviewChanged_shouldKeepOnlyTheFindingsThatChangeItsOwnTestCase_droppingTheWholeSetOnesWithAWarning() {
        var session = drafts("First", "Second");
        markOnlyChanged(session, "DRAFT-1");
        var addition = finding(null, ADD_TEST_CASE, null);
        review.returning(feedback(finding("DRAFT-2", MODIFY, null, "DRAFT-2", "PROJ-T404", "DRAFT-1"),
                finding("DRAFT-1", DELETE_TEST_CASE, null), addition, finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, null, "DRAFT-2")));

        var logged = loggedMessagesOf(TestCaseReviewer.class, () -> reviewer().reviewChanged(session));

        assertThat(session.findings().get("DRAFT-1")).singleElement().satisfies(finding -> {
            assertThat(finding.action()).isEqualTo(MODIFY);
            assertThat(finding.ownerTestCaseId()).isEqualTo("DRAFT-1");
            assertThat(finding.relatedTestCaseIds()).isEmpty();
        });
        assertThat(logged).filteredOn(line -> line.startsWith("Dropping the whole-set finding reported by the review of DRAFT-1: "))
                .hasSize(3).anySatisfy(line -> assertThat(line).endsWith(addition.toString()));
        assertThat(logged).filteredOn(line -> line.startsWith("The review of DRAFT-1 named the owner DRAFT-2 and the related test cases "
                        + "[DRAFT-2, PROJ-T404, DRAFT-1] for its finding")).singleElement().asString()
                .endsWith("it is kept as a finding of DRAFT-1 alone");
    }

    @Test
    void reviewChanged_shouldKeepAFindingOwnedByItsTestCaseAsItIs_withoutAWarning() {
        var session = drafts("First");
        review.returning(feedback(finding("DRAFT-1", MODIFY, null)));

        var logged = loggedMessagesOf(TestCaseReviewer.class, () -> reviewer().reviewChanged(session));

        assertThat(session.findings().get("DRAFT-1")).singleElement().extracting(ReviewFinding::ownerTestCaseId).isEqualTo("DRAFT-1");
        assertThat(logged).noneMatch(line -> line.startsWith("The review of DRAFT-1 named the owner"));
    }

    @Test
    void reviewChanged_shouldRunNoDuplicateCheck() {
        var session = drafts("First");
        review.returning(feedback());

        reviewer().reviewChanged(session);

        verifyNoInteractions(vectorSearch);
        assertThat(session.duplicateChecks()).isEmpty();
    }

    @Test
    void reviewChanged_shouldPutTheReviewSectionOfTheLatestReworkOfAChangedTestCaseAfterIt() {
        var session = draftsWithSteps("First", "Second");
        markOnlyChanged(session, "DRAFT-2");
        session.setRefinementNote("DRAFT-2", NOTE);
        review.returning(feedback());

        reviewer().reviewChanged(session);

        var message = texts(review.lastMessage());
        assertThat(message).hasSize(4);
        assertThat(message.get(2)).startsWith("## Test case under review (ID DRAFT-2)\n");
        assertThat(message.get(3)).isEqualTo(NOTE.reviewSection());
    }

    @Test
    void reviewChanged_shouldPutTheReviewSectionOfAFixedTestCaseBeforeItsPreviousVersion() {
        var session = draftsWithSteps("First");
        session.replaceFixed("DRAFT-1", withSteps(testCase("First fixed")));
        session.setRefinementNote("DRAFT-1", NOTE);
        review.returning(feedback());

        reviewer().reviewChanged(session);

        var message = texts(review.lastMessage());
        assertThat(message.get(3)).isEqualTo(NOTE.reviewSection());
        assertThat(message.get(4)).startsWith("## Previous version of the test case under review\n");
    }

    @Test
    void reviewChanged_shouldAddTheReviewSectionOfAFailedRework_andStillReview() {
        var session = draftsWithSteps("First");
        var failed = new FixedNote(true, "The rework failed.", "line");
        session.setRefinementNote("DRAFT-1", failed);
        review.returning(feedback());

        reviewer().reviewChanged(session);

        assertThat(texts(review.lastMessage()).get(3)).isEqualTo(failed.reviewSection());
        assertThat(session.findings()).containsExactly(Map.entry("DRAFT-1", List.of()));
    }

    @Test
    void reviewChanged_shouldAddNoReviewSection_whenTheTestCaseHasNoReworkNote() {
        var session = draftsWithSteps("First");
        review.returning(feedback());

        reviewer().reviewChanged(session);

        assertThat(review.lastMessage()).hasSize(3);
    }

    @Test
    void reviewChanged_shouldFail_whenAReviewReturnsNoResult() {
        var session = drafts("First");
        review.returning(new IllegalStateException("provider down"));

        assertThatThrownBy(() -> reviewer().reviewChanged(session)).hasMessageContaining("provider down");
        assertThat(session.changedTestCaseIds()).containsExactly("DRAFT-1");
        assertThat(session.findings()).isEmpty();
    }

    @Test
    void reviewSet_shouldShowEveryTestCaseWithTheFindingsOfItsReview_afterTheStoryContext() {
        var session = reviewed("First", "Second");
        var ownFinding = finding("DRAFT-1", MODIFY, null);
        session.setFindings("DRAFT-1", List.of(ownFinding));
        var gap = finding(null, ADD_TEST_CASE, null);
        suiteReview.returning(new TestSuiteReview(null, List.of(gap)));

        var logged = loggedMessagesOf(TestCaseReviewer.class, () -> reviewer().reviewSet(session));

        var message = texts(suiteReview.lastMessage());
        assertThat(message).hasSize(3);
        assertThat(message.getFirst()).isEqualTo(STORY_PART);
        assertThat(message.get(1)).startsWith("## Acceptance criteria\n");
        assertThat(message.get(2)).startsWith("## Test cases\n\n### ID DRAFT-1\nName: First\n")
                .contains("Acceptance criteria: AC-1\n\n#### Findings of its individual review\n%s\n\n### ID DRAFT-2\nName: Second\n"
                        .formatted(JsonMappers.toJson(List.of(ownFinding))))
                .contains("\"ownerTestCaseId\":\"DRAFT-1\"")
                .endsWith("#### Findings of its individual review\n[]");
        assertThat(session.suiteFindings()).containsExactly(gap);
        assertThat(logged).contains("Reviewing the whole set of 2 test case(s).", "The whole-set review reported 1 finding(s).");
    }

    @Test
    void reviewSet_shouldShowEachDeletedTestCaseWithTheFindingThatDeletedIt() {
        var session = reviewed("First", "Old");
        var deletedBy = finding("DRAFT-2", DELETE_TEST_CASE, null, "DRAFT-1");
        session.delete("DRAFT-2", deletedBy, DELETED);
        suiteReview.returning(new TestSuiteReview(null, List.of()));

        reviewer().reviewSet(session);

        assertThat(texts(suiteReview.lastMessage()).get(3)).isEqualTo("""
                ## Deleted test cases

                ### ID DRAFT-2
                Name: Old

                Objective: Summary of Old

                Preconditions:\s

                Acceptance criteria: AC-1

                #### Finding which deleted it
                %s""".formatted(JsonMappers.toJson(deletedBy)));
    }

    @Test
    void reviewSet_shouldShowTheExistingTestCasesTheCheckReportedForATestCase_withTheirVerdict() {
        var session = reviewed("First", "Second");
        session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of(new OverlappingTestCase("PROJ-T9", "Both log in.", true),
                new OverlappingTestCase("PROJ-T8", "Both open the form.", false))));
        session.setDuplicateCheck("DRAFT-2", new DuplicateCheck(List.of()));
        suiteReview.returning(new TestSuiteReview(null, List.of()));

        reviewer().reviewSet(session);

        var testCases = texts(suiteReview.lastMessage()).get(2);
        assertThat(testCases).contains("""
                #### Existing test cases of the project which the duplicate check reported for it
                - PROJ-T9 (fully covered): Both log in.
                - PROJ-T8 (partially overlapping): Both open the form.

                ### ID DRAFT-2""");
        assertThat(testCases.substring(testCases.indexOf("### ID DRAFT-2"))).doesNotContain("Existing test cases");
    }

    @Test
    void reviewSet_shouldMarkADeletedTestCaseThatAnExistingOneFullyCovers_andReviewAnEmptySet() {
        var session = reviewed("Covered");
        session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of(new OverlappingTestCase("PROJ-T9", "Both log in.", true))));
        session.delete("DRAFT-1", finding("DRAFT-1", DELETE_TEST_CASE, null, "PROJ-T9"), DELETED);
        suiteReview.returning(new TestSuiteReview(null, List.of()));

        reviewer().reviewSet(session);

        var message = texts(suiteReview.lastMessage());
        assertThat(message.get(2)).isEqualTo("## Test cases\nNone: every test case of the design was deleted.");
        assertThat(message.get(3)).contains("### ID DRAFT-1\nName: Covered")
                .endsWith("#### Never restored\nAn existing test case of the project covers it completely.");
    }

    @Test
    void reviewSet_shouldRequestNoReviewSectionOfARework() {
        var session = reviewed("First");
        suiteReview.returning(new TestSuiteReview(null, List.of()));

        var testCaseId = session.testCases().firstEntry().getKey();
        session.setRefinementNote(testCaseId, NOTE);

        reviewer().reviewSet(session);

        assertThat(String.join("", texts(suiteReview.lastMessage()))).doesNotContain(NOTE.reviewSection());
    }

    @Test
    void checkDuplicates_shouldSearchTheProjectsSavedTestCasesByContent_withoutIndexingAnything() {
        reviewer().checkDuplicates(reviewed("First"));

        var filter = new VectorFilter(List.of(new FieldCondition("source", new MatchValue("test_case")),
                new FieldCondition("projectKey", new MatchValue("PROJ"))),
                List.of(new FieldCondition("testCaseKey", new MatchValue("DRAFT-1"))));
        verify(vectorSearch).search(new VectorQuery("test_cases", List.of("Name: First\n\nObjective: Summary of First\n\nPreconditions: "),
                filter, 5, 0.8, true));
        verify(vectorSearch, never()).scrollPayloads(any(), any(), any());
    }

    @Test
    void checkDuplicates_shouldCheckEveryTestCaseWithoutACheckOnce() {
        var session = reviewed("First", "Second", "Third");
        session.setDuplicateCheck("DRAFT-3", new DuplicateCheck(List.of()));

        reviewer().checkDuplicates(session);

        verify(vectorSearch, times(2)).search(any());
        assertThat(session.duplicateChecks()).containsOnlyKeys("DRAFT-1", "DRAFT-2", "DRAFT-3");
    }

    @Test
    void checkDuplicates_shouldFindNoDuplicates_withoutAskingTheJudge_whenThereAreNoCandidates() {
        var session = reviewed("First");

        var logged = loggedMessagesOf(TestCaseReviewer.class, () -> reviewer().checkDuplicates(session));

        assertThat(judge.messages()).isEmpty();
        assertThat(session.duplicateChecks()).containsExactly(Map.entry("DRAFT-1", new DuplicateCheck(List.of())));
        assertThat(logged).contains("No duplicate candidates found for test case DRAFT-1 of project PROJ.");
    }

    @Test
    void checkDuplicates_shouldJudgeEachCandidateKeyOnce_andKeepOnlyTheVerdictsAboutCandidates() {
        var session = reviewed("First");
        when(vectorSearch.search(any())).thenReturn(List.of(hit("PROJ-T7", "seven"), hit("PROJ-T7", "seven again"),
                hit("DRAFT-1", "itself"), hit("", "no key"), new ScoredPoint("p-0", 0.9, null), hit("PROJ-T8", "eight")));
        var overlap = new OverlappingTestCase("PROJ-T7", "Same as PROJ-T7", false);
        judge.returning(new TestCaseDuplicateJudgement(null, List.of(overlap, new OverlappingTestCase("PROJ-T404", "Invented", true))));

        var logged = loggedMessagesOf(TestCaseReviewer.class, () -> reviewer().checkDuplicates(session));

        assertThat(texts(judge.lastMessage())).singleElement().isEqualTo("""
                ## Test case under review (DRAFT-1)
                Name: First

                Objective: Summary of First

                Preconditions:

                ## Duplicate candidates

                ### Candidate PROJ-T7
                seven

                ### Candidate PROJ-T8
                eight""");
        assertThat(session.duplicateChecks()).containsExactly(Map.entry("DRAFT-1", new DuplicateCheck(List.of(overlap))));
        assertThat(logged).contains("Judging 2 duplicate candidate(s) for test case DRAFT-1.",
                "The duplicate judge named PROJ-T404, which is no candidate of test case DRAFT-1; ignoring it.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"search", "judgement"})
    void checkDuplicates_shouldFailLoudly_whenAStageFails(String stage) {
        var session = reviewed("First");
        if (stage.equals("search")) {
            when(vectorSearch.search(any())).thenThrow(new IllegalStateException("down"));
        } else {
            when(vectorSearch.search(any())).thenReturn(List.of(hit("PROJ-T7", "seven")));
            judge.returning(new IllegalStateException("down"));
        }

        var logged = loggedMessagesOf(TestCaseReviewer.class, () -> assertThatThrownBy(() -> reviewer().checkDuplicates(session))
                .isInstanceOf(DuplicateCheckException.class)
                .hasMessage("""
                        The duplicate check failed for 1 of 1 test case(s): \
                        Duplicate check %s failed for test case(s) DRAFT-1 of project PROJ: down""".formatted(stage))
                .cause().isInstanceOf(DuplicateCheckException.class).cause().hasMessage("down"));

        assertThat(session.duplicateChecks()).isEmpty();
        assertThat(logged)
                .contains("Duplicate check %s failed for test case(s) DRAFT-1 of project PROJ; aborting the review.".formatted(stage));
    }

    @Test
    void checkDuplicates_shouldKeepTheSuccessfulChecks_soThatARepeatedCheckRunsOnlyTheFailedOnes() {
        var session = reviewed("First", "Second");
        var secondDown = new boolean[]{true};
        var searched = new CopyOnWriteArrayList<String>();
        when(vectorSearch.search(any())).thenAnswer(invocation -> {
            var text = invocation.<VectorQuery>getArgument(0).texts().getFirst();
            searched.add(text.lines().findFirst().orElseThrow());
            if (text.contains("Second") && secondDown[0]) {
                throw new IllegalStateException("down");
            }
            return List.of();
        });
        var reviewer = reviewer();

        assertThatThrownBy(() -> reviewer.checkDuplicates(session)).isInstanceOf(DuplicateCheckException.class)
                .hasMessageStartingWith("The duplicate check failed for 1 of 2 test case(s): ").hasMessageContaining("DRAFT-2");
        assertThat(session.duplicateChecks()).containsExactly(Map.entry("DRAFT-1", new DuplicateCheck(List.of())));
        secondDown[0] = false;
        reviewer.checkDuplicates(session);

        assertThat(searched).containsExactlyInAnyOrder("Name: First", "Name: Second", "Name: Second");
        assertThat(session.duplicateChecks()).containsOnlyKeys("DRAFT-1", "DRAFT-2");
    }

    @Test
    void checkDuplicates_shouldRunTheChecksOfTheTestCasesAtTheSameTime() {
        var session = reviewed("First", "Second");
        var bothStarted = new CountDownLatch(2);
        when(vectorSearch.search(any())).thenAnswer(_ -> {
            bothStarted.countDown();
            awaitOrFail(bothStarted);
            return List.of();
        });

        reviewer().checkDuplicates(session);

        assertThat(session.duplicateChecks()).containsOnlyKeys("DRAFT-1", "DRAFT-2");
    }

    @Test
    void checkDuplicates_shouldFailOnlyTheCheckWhoseJudgementTheGuardRejected() {
        var session = reviewed("First", "Second");
        when(vectorSearch.search(any())).thenReturn(List.of(hit("PROJ-T7", "seven")));
        var rejection = new PromptGuardException("The prompt guard rejected the request");
        judge.respondingWith(message -> texts(message).getFirst().contains("Name: Second")
                ? rejection
                : new TestCaseDuplicateJudgement(null, List.of()));

        assertThatThrownBy(() -> reviewer().checkDuplicates(session)).isInstanceOf(DuplicateCheckException.class)
                .hasMessageContaining("failed for 1 of 2").hasMessageContaining("The prompt guard rejected the request")
                .cause().isInstanceOf(DuplicateCheckException.class).cause().isSameAs(rejection);
        assertThat(session.duplicateChecks()).containsOnlyKeys("DRAFT-1");
        verify(budgetManager).checkAllBudgets();
    }

    @Test
    void checkDuplicates_shouldLetAnErrorOfOneCheckPropagateUnchanged_keepingTheOtherChecks() {
        var session = reviewed("First", "Second");
        var error = new OutOfMemoryError("Java heap space");
        when(vectorSearch.search(any())).thenAnswer(invocation -> {
            if (invocation.<VectorQuery>getArgument(0).texts().getFirst().contains("Second")) {
                throw error;
            }
            return List.of();
        });

        assertThatThrownBy(() -> reviewer().checkDuplicates(session)).isSameAs(error);
        assertThat(session.duplicateChecks()).containsOnlyKeys("DRAFT-1");
    }

    @Test
    void checkDuplicates_shouldEndWithTheBudgetError_keepingTheOtherChecks_whenAJudgementExhaustsTheBudget() {
        var session = reviewed("First", "Second");
        when(vectorSearch.search(any())).thenAnswer(invocation -> invocation.<VectorQuery>getArgument(0).texts().getFirst()
                .contains("Second") ? List.of(hit("PROJ-T7", "seven")) : List.of());
        doThrow(new BudgetExceededException("Token budget exceeded: 1001 > 1000")).when(judgeAgent).judge(anyList());

        assertThatThrownBy(() -> reviewer().checkDuplicates(session)).isInstanceOf(BudgetExceededException.class);
        assertThat(session.duplicateChecks()).containsOnlyKeys("DRAFT-1");
    }

    private TestCaseReviewer reviewer() {
        return new TestCaseReviewer(new ReviewAgents(reviewAgent, suiteAgent, judgeAgent), new StoryContext(jira), vectorSearch, config,
                budgetManager);
    }

    private static DesignSession drafts(String... names) {
        return session(Stream.of(names).map(TestCaseReviewerTest::testCase));
    }

    private static DesignSession draftsWithSteps(String... names) {
        return session(Stream.of(names).map(name -> withSteps(testCase(name))));
    }

    private static DesignSession session(Stream<DesignedTestCase> testCases) {
        var session = new DesignSession("PROJ-1");
        session.setStoryContent("Story content");
        session.setAttachments(new LinkedHashMap<>());
        session.setAcceptanceCriteria(CRITERIA);
        testCases.forEach(session::addDraft);
        return session;
    }

    private static DesignSession reviewed(String... names) {
        var session = drafts(names);
        session.clearChangedTestCaseIds();
        session.testCases().keySet().forEach(testCaseId -> session.setFindings(testCaseId, List.of()));
        return session;
    }

    // The session marks every new draft changed, so the others are marked reviewed first.
    private static void markOnlyChanged(DesignSession session, String testCaseId) {
        var testCase = session.testCases().get(testCaseId);
        session.clearChangedTestCaseIds();
        session.replaceFixed(testCaseId, testCase);
        session.recordReview(testCaseId, session.findings().getOrDefault(testCaseId, List.of()));
    }

    private static DesignedTestCase withSteps(DesignedTestCase testCase) {
        return testCase.withPreconditionsAndSteps(testCase.preconditions(), List.of(new TestStep("Log in", List.of(), "Logged in")));
    }

    private static DesignedTestCase testCase(String name) {
        return new DesignedTestCase(null, List.of(), name, "Summary of %s".formatted(name), "", "", List.of(), "PROJ-1", List.of("AC-1"));
    }

    private static TestCaseReviewFeedback feedback(ReviewFinding... findings) {
        return new TestCaseReviewFeedback(null, List.of(findings));
    }

    private static ReviewFinding finding(String owner, FindingAction action, String criterionId, String... related) {
        return new ReviewFinding(owner, action, HIGH, COVERAGE_GAP.name(), "A problem", "A fix", criterionId, List.of(related));
    }

    private static ScoredPoint hit(String testCaseKey, String text) {
        var payload = JsonNodeFactory.instance.objectNode().put("testCaseKey", testCaseKey).put("text", text);
        return new ScoredPoint("point-%s".formatted(testCaseKey), 0.9, payload);
    }

    private static List<String> texts(List<Content> message) {
        return message.stream().map(content -> ((TextContent) content).text()).toList();
    }

    private static void awaitOrFail(CountDownLatch latch) {
        try {
            if (!latch.await(5, SECONDS)) {
                throw new IllegalStateException("The other runs did not run at the same time");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Nested
    class SuiteReviewValidationTests {

        static Stream<Arguments> unusableFindings() {
            return Stream.of(
                    argumentSet("unknown owner", List.of(finding("DRAFT-8", MODIFY)),
                            "Unknown test case IDs [DRAFT-8]; name only the test cases [DRAFT-1, DRAFT-2, DRAFT-3], and as related test "
                                    + "cases of the owner's finding the existing test cases which the duplicate check reported for the "
                                    + "owner: []."),
                    argumentSet("deleted owner", List.of(finding("DRAFT-4", MODIFY)), "Unknown test case IDs [DRAFT-4]; name only"),
                    argumentSet("existing test case as owner", List.of(finding("PROJ-T9", MODIFY, "DRAFT-1")),
                            "Unknown test case IDs [PROJ-T9]; name only"),
                    argumentSet("existing test case reported for another test case", List.of(finding("DRAFT-2", MODIFY, "PROJ-T9")),
                            "Unknown test case IDs [PROJ-T9]; name only the test cases [DRAFT-1, DRAFT-2, DRAFT-3], and as related "
                                    + "test cases of the owner's finding the existing test cases which the duplicate check reported for "
                                    + "the owner: []."),
                    argumentSet("existing test case named by an addition", List.of(finding(null, ADD_TEST_CASE, "PROJ-T9")),
                            "Unknown test case IDs [PROJ-T9]"),
                    argumentSet("unknown related", List.of(finding("DRAFT-1", MODIFY, "PROJ-T5")), "Unknown test case IDs [PROJ-T5]"),
                    argumentSet("owned addition", List.of(finding("DRAFT-1", ADD_TEST_CASE)),
                            "An 'ADD_TEST_CASE' finding has no owner test case, but 'DRAFT-1' was given."),
                    argumentSet("ownerless deletion", List.of(finding(null, DELETE_TEST_CASE)),
                            "A 'DELETE_TEST_CASE' finding needs exactly one owner test case: 'A problem'."),
                    argumentSet("step removal against a deletion",
                            List.of(finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, "DRAFT-2"), finding("DRAFT-2", DELETE_TEST_CASE)),
                            "The 'REMOVE_DUPLICATE_STEPS' finding of 'DRAFT-1' points at [DRAFT-2], which is deleted."),
                    argumentSet("step removal of a deletion",
                            List.of(finding("DRAFT-1", DELETE_TEST_CASE), finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, "DRAFT-2")),
                            "The 'REMOVE_DUPLICATE_STEPS' finding of 'DRAFT-1' points at [DRAFT-1], which is deleted."),
                    argumentSet("mutual step removal",
                            List.of(finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, "DRAFT-2"),
                                    finding("DRAFT-2", REMOVE_DUPLICATE_STEPS, "DRAFT-1")),
                            "'DRAFT-1' and 'DRAFT-2' remove their shared steps from each other; remove them from one only."),
                    argumentSet("deleted test case named by a modification", List.of(finding("DRAFT-1", MODIFY, "DRAFT-4")),
                            """
                                    The deleted test cases [DRAFT-4] may be named only by an 'ADD_TEST_CASE' finding which restores them, \
                                    not by the 'MODIFY' finding of 'DRAFT-1'."""),
                    argumentSet("unknown acceptance criterion", List.of(withCriterion(finding("DRAFT-1", MODIFY), "AC-9")),
                            "Unknown acceptance criteria IDs [AC-9]; use only [AC-1, AC-2]."));
        }

        @ParameterizedTest
        @MethodSource("unusableFindings")
        void errors_shouldNameWhatMakesTheFindingsUnusable(List<ReviewFinding> findings, String error) {
            assertThat(SuiteReviewValidation.errors(findings, withOverlap(withDeleted("First", "Second", "Third"))))
                    .anySatisfy(reason -> assertThat(reason).startsWith(error));
        }

        @Test
        void errors_shouldNameEveryReasonAtOnce_findingReasonsFirst() {
            var findings = List.of(finding("DRAFT-8", MODIFY), withCriterion(finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, "DRAFT-2"), "AC-9"),
                    finding("DRAFT-2", REMOVE_DUPLICATE_STEPS, "DRAFT-1"));

            assertThat(SuiteReviewValidation.errors(findings, withDeleted("First", "Second"))).containsExactly(
                    "Unknown test case IDs [DRAFT-8]; name only the test cases [DRAFT-1, DRAFT-2], and as related test cases of the "
                            + "owner's finding the existing test cases which the duplicate check reported for the owner: [].",
                    "'DRAFT-1' and 'DRAFT-2' remove their shared steps from each other; remove them from one only.",
                    "Unknown acceptance criteria IDs [AC-9]; use only [AC-1, AC-2].");
        }

        @Test
        void errors_shouldAcceptAFindingNamingTheExistingTestCaseThatTheCheckReportedForItsOwner() {
            var findings = List.of(finding("DRAFT-1", MODIFY, "PROJ-T9"), finding("DRAFT-1", DELETE_TEST_CASE, "PROJ-T9"));

            assertThat(SuiteReviewValidation.errors(findings, withOverlap(session("First", "Second")))).isEmpty();
        }

        @Test
        void errors_shouldLeaveDeletionsThatWouldLoseCoverageToTheFix() {
            var findings = List.of(finding("DRAFT-1", DELETE_TEST_CASE, "DRAFT-2"), finding("DRAFT-2", DELETE_TEST_CASE, "DRAFT-1"));

            assertThat(SuiteReviewValidation.errors(findings, session("First", "Second"))).isEmpty();
        }

        @Test
        void errors_shouldRefuseToRestoreATestCaseThatAnExistingOneFullyCovers() {
            var session = withOverlap(session("First", "Second"));
            session.delete("DRAFT-1", finding("DRAFT-1", DELETE_TEST_CASE, "PROJ-T9"), DELETED);

            assertThat(SuiteReviewValidation.errors(List.of(finding(null, ADD_TEST_CASE, "DRAFT-1")), session)).containsExactly(
                    "The deleted test cases [DRAFT-1] are fully covered by existing test cases of the project, "
                            + "so they are never restored.");
        }

        @Test
        void errors_shouldReportAMutualStepRemovalOnce_andASelfReferenceNotAtAll() {
            var findings = List.of(finding("DRAFT-2", REMOVE_DUPLICATE_STEPS, "DRAFT-1"),
                    finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, "DRAFT-2"), finding("DRAFT-3", REMOVE_DUPLICATE_STEPS, "DRAFT-3"));

            assertThat(SuiteReviewValidation.errors(findings, session("First", "Second", "Third")))
                    .containsExactly("'DRAFT-1' and 'DRAFT-2' remove their shared steps from each other; remove them from one only.");
        }

        @Test
        void errors_shouldAcceptAMergeAndARestore() {
            var findings = List.of(finding("DRAFT-1", DELETE_TEST_CASE, "DRAFT-2"),
                    withCriterion(finding("DRAFT-2", MODIFY, "DRAFT-1"), "AC-1"),
                    withCriterion(finding(null, ADD_TEST_CASE, "DRAFT-4"), "AC-2"));

            assertThat(SuiteReviewValidation.errors(findings, withDeleted("First", "Second", "Third"))).isEmpty();
        }

        @Test
        void errors_shouldAcceptUsableFindings() {
            var findings = List.of(finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, "DRAFT-2"), finding(null, ADD_TEST_CASE));

            assertThat(SuiteReviewValidation.errors(findings, session("First", "Second"))).isEmpty();
        }

        @Test
        void errors_shouldAcceptNoFindings_evenForADesignWithoutTestCases() {
            assertThat(SuiteReviewValidation.errors(List.of(), session())).isEmpty();
        }

        static DesignSession session(String... names) {
            var session = new DesignSession("PROJ-1");
            session.setAcceptanceCriteria(List.of(new AcceptanceCriterion("AC-1", "Criterion 1", ""),
                    new AcceptanceCriterion("AC-2", "Criterion 2", "")));
            Stream.of(names).forEach(name -> session.addDraft(testCase(name)));
            return session;
        }

        // The duplicate check of DRAFT-1 reports the existing test case PROJ-T9 as fully covering it.
        static DesignSession withOverlap(DesignSession session) {
            session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of(new OverlappingTestCase("PROJ-T9", "Both log in.", true))));
            return session;
        }

        // The drafts of the names, then one more draft, which is deleted: DRAFT-4 after three names.
        static DesignSession withDeleted(String... names) {
            var session = session(names);
            var deletedId = session.addDraft(testCase("Old"));
            session.delete(deletedId, finding(deletedId, DELETE_TEST_CASE, "DRAFT-1"), DELETED);
            return session;
        }

        static ReviewFinding finding(String owner, FindingAction action, String... related) {
            return new ReviewFinding(owner, action, HIGH, COVERAGE_GAP.name(), "A problem", "A fix", null, List.of(related));
        }

        private static ReviewFinding withCriterion(ReviewFinding finding, String criterionId) {
            return new ReviewFinding(finding.ownerTestCaseId(), finding.action(), finding.severity(), finding.category(),
                    finding.description(), finding.suggestedFix(), criterionId, finding.relatedTestCaseIds());
        }

        private static DesignedTestCase testCase(String name) {
            return new DesignedTestCase(null, List.of(), name, "Summary of %s".formatted(name), "", "", List.of(), "PROJ-1",
                    List.of("AC-1"));
        }
    }

    @Nested
    class ReviewResultToolTests {
        private static final Set<String> CATEGORIES = Set.of("COVERAGE_GAP", "FURTHER_KIND");
        private final ReviewResultTool.TestCase testCaseTool = new ReviewResultTool.TestCase(SuiteReviewValidationTests.session("First"),
                CATEGORIES);

        @Test
        void returnTestCaseReview_shouldReturnTheReview_whenItsFindingsNameOnlyKnownCriteria() {
            var review = new TestCaseReviewFeedback(null,
                    List.of(withCriterion("DRAFT-1", "AC-2"), SuiteReviewValidationTests.finding("X", MODIFY)));

            assertThat(testCaseTool.returnTestCaseReview(review)).isSameAs(review);
        }

        @Test
        void returnTestCaseReview_shouldSendTheReviewBack_namingTheUnknownAndTheKnownCriteriaSorted() {
            var review = new TestCaseReviewFeedback(null, List.of(withCriterion("DRAFT-1", "AC-9"), withCriterion("DRAFT-1", "AC-3")));

            assertThatThrownBy(() -> testCaseTool.returnTestCaseReview(review))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("Unknown acceptance criteria IDs [AC-3, AC-9]; use only [AC-1, AC-2].");
        }

        @Test
        void returnTestCaseReview_shouldSendTheReviewBack_namingTheUnknownCategoriesAndTheGivenOnesSorted() {
            var review = new TestCaseReviewFeedback(null, List.of(ofCategory("GUESSED"), ofCategory("COVERAGE_GAP")));

            assertThatThrownBy(() -> testCaseTool.returnTestCaseReview(review))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("Unknown finding categories [GUESSED]; use only [COVERAGE_GAP, FURTHER_KIND].");
        }

        @Test
        void returnTestCaseReview_shouldAcceptAFurtherCategoryItWasGiven() {
            var review = new TestCaseReviewFeedback(null, List.of(ofCategory("FURTHER_KIND")));

            assertThat(testCaseTool.returnTestCaseReview(review)).isSameAs(review);
        }

        private static ReviewFinding ofCategory(String category) {
            return new ReviewFinding("DRAFT-1", MODIFY, HIGH, category, "A problem", "A fix", "AC-1", List.of());
        }

        @Test
        void returnTestSuiteReview_shouldSendTheReviewBackWithEveryReasonOnItsOwnLine_whenItsFindingsAreUnusable() {
            var suiteTool = new ReviewResultTool.Suite(SuiteReviewValidationTests.session("First", "Second"), CATEGORIES);
            var review = new TestSuiteReview(null, List.of(SuiteReviewValidationTests.finding("DRAFT-1", ADD_TEST_CASE),
                    SuiteReviewValidationTests.finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, "DRAFT-2"),
                    SuiteReviewValidationTests.finding("DRAFT-2", REMOVE_DUPLICATE_STEPS, "DRAFT-1")));

            assertThatThrownBy(() -> suiteTool.returnTestSuiteReview(review))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("""
                            An 'ADD_TEST_CASE' finding has no owner test case, but 'DRAFT-1' was given.
                            'DRAFT-1' and 'DRAFT-2' remove their shared steps from each other; remove them from one only.""");
        }

        @Test
        void returnTestSuiteReview_shouldReturnTheReview_whenItsFindingsAreUsable() {
            var suiteTool = new ReviewResultTool.Suite(SuiteReviewValidationTests.session("First"), CATEGORIES);
            var review = new TestSuiteReview(null, List.of(SuiteReviewValidationTests.finding(null, ADD_TEST_CASE)));

            assertThat(suiteTool.returnTestSuiteReview(review)).isSameAs(review);
        }

        @Test
        void resultTools_shouldAskForTheReview_whenTheModelSentNone() {
            assertThatThrownBy(() -> testCaseTool.returnTestCaseReview(null)).isInstanceOf(ToolExecutionException.class)
                    .hasMessage("The findings of the review are missing; return them.");
            assertThatThrownBy(() -> new ReviewResultTool.Suite(SuiteReviewValidationTests.session(), CATEGORIES).returnTestSuiteReview(null))
                    .isInstanceOf(ToolExecutionException.class).hasMessageContaining("missing");
        }

        private static ReviewFinding withCriterion(String owner, String criterionId) {
            return new ReviewFinding(owner, MODIFY, HIGH, COVERAGE_GAP.name(), "A problem", "A fix", criterionId, List.of());
        }
    }
}
