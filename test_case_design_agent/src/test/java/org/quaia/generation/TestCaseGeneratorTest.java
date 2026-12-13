// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.generation;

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
import org.quaia.agents.AcceptanceCriteriaAgent;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriteria;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.AgentScript;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.agents.TestCaseCreationAgent;
import org.quaia.agents.TestCaseCreationAgent.GeneratedTestCases;
import org.quaia.agents.TestCaseFixerAgent;
import org.quaia.agents.TestStepsAgent;
import org.quaia.agents.TestStepsAgent.TestStepSequence;
import org.quaia.agents.TestStepsAgent.TestStepSequences;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChange;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.utils.JsonMappers;
import org.quaia.design.DesignSession;
import org.quaia.design.DesignSession.DeletedTestCase;
import org.quaia.design.DesignSession.DuplicateCheck;
import org.quaia.design.DesignSession.PreviousReview;
import org.quaia.design.DesignSession.RefinementNote;
import org.quaia.dto.DesignFixtures.FixedNote;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.ReviewFinding;
import org.quaia.dto.ReviewFinding.FindingAction;
import org.quaia.dto.ReviewFinding.FindingSeverity;
import org.quaia.generation.DraftRefinement.Refined;
import org.quaia.generation.DraftRefinement.Refiner;
import org.quaia.generation.TestCaseGenerator.GenerationAgents;
import org.quaia.generation.TestCaseGenerator.KnownCriteriaResultTool;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.DELETED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.MERGED;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.dto.ReviewFinding.FindingAction.ADD_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.MODIFY;
import static org.quaia.dto.ReviewFinding.FindingAction.REMOVE_DUPLICATE_STEPS;
import static org.quaia.dto.ReviewFinding.FindingCategory.COVERAGE_GAP;
import static org.quaia.dto.ReviewFinding.FindingSeverity.CRITICAL;
import static org.quaia.dto.ReviewFinding.FindingSeverity.HIGH;
import static org.quaia.dto.ReviewFinding.FindingSeverity.LOW;
import static org.quaia.dto.ReviewFinding.FindingSeverity.MEDIUM;
import static org.quaia.generation.TestCaseGenerator.NOTHING_TO_FIX;

@ExtendWith(MockitoExtension.class)
class TestCaseGeneratorTest {
    private static final List<AcceptanceCriterion> CRITERIA =
            List.of(new AcceptanceCriterion("AC-1", "Criterion 1", ""), new AcceptanceCriterion("AC-2", "Criterion 2", ""));
    private static final String STORY_PART = "## Jira issue content\nStory content";
    private static final String POLICY_START = "=== Attachment 1 of 1: \"policy.md\" - start ===";
    private static final String POLICY_END = "=== Attachment 1 of 1: \"policy.md\" - end ===";
    private static final String CRITERIA_PART = """
            ## Acceptance criteria
            [{"id":"AC-1","text":"Criterion 1","additionalInfo":""},{"id":"AC-2","text":"Criterion 2","additionalInfo":""}]""";

    @Mock
    private JiraRestClient jira;

    private final BudgetManager budgetManager = spy(new BudgetManager(new AgentConfig()));
    private final AcceptanceCriteriaAgent acceptanceCriteriaAgent = mock(AcceptanceCriteriaAgent.class, CALLS_REAL_METHODS);
    private final TestStepsAgent testStepsAgent = mock(TestStepsAgent.class, CALLS_REAL_METHODS);
    private final TestCaseCreationAgent creationAgent = mock(TestCaseCreationAgent.class, CALLS_REAL_METHODS);
    private final TestCaseFixerAgent fixerAgent = mock(TestCaseFixerAgent.class, CALLS_REAL_METHODS);
    private final AgentScript acceptanceCriteria = new AgentScript();
    private final AgentScript testSteps = new AgentScript();
    private final AgentScript creation = new AgentScript();
    private final AgentScript fixer = new AgentScript();

    @BeforeEach
    void setUp() {
        lenient().doAnswer(invocation -> acceptanceCriteria.answer(invocation.getArgument(0))).when(acceptanceCriteriaAgent)
                .extract(anyList());
        lenient().doAnswer(invocation -> testSteps.answer(invocation.getArgument(0))).when(testStepsAgent).generate(anyList());
        lenient().doAnswer(invocation -> creation.answer(invocation.getArgument(0))).when(creationAgent).create(anyList());
        lenient().doAnswer(invocation -> fixer.answer(invocation.getArgument(0))).when(fixerAgent).fix(anyList());
    }

    @Test
    void generate_shouldStoreTheCriteriaAndAddTheTestCasesAsDrafts_fromTheStoryContext() {
        var policy = TextContent.from("At most 3 reset requests per hour.");
        when(jira.attachments("PROJ-1")).thenReturn(attachments(Map.of("policy.md", policy)));
        acceptanceCriteria.returning(new AcceptanceCriteria(null, CRITERIA, false));
        testSteps.returning(new TestStepSequences(null, List.of()));
        creation.returning(generated(testCase("First"), testCase("Second", "AC-2")));
        var session = new DesignSession("PROJ-1");
        session.setStoryContent("Story content");

        var summary = generator().generate(session);

        assertThat(summary).isEqualTo("""
                Extracted 2 acceptance criteria; generated test cases: DRAFT-1 (AC-1), DRAFT-2 (AC-2); \
                acceptance criteria without a test case: none.""");
        assertThat(session.acceptanceCriteria()).isEqualTo(CRITERIA);
        assertThat(session.testCases())
                .containsExactly(Map.entry("DRAFT-1", testCase("First")), Map.entry("DRAFT-2", testCase("Second", "AC-2")));
        assertThat(session.changedTestCaseIds()).containsExactly("DRAFT-1", "DRAFT-2");
        assertThat(acceptanceCriteria.lastMessage())
                .containsExactly(TextContent.from(STORY_PART), TextContent.from(POLICY_START), policy, TextContent.from(POLICY_END));
        var storyContext = List.of(TextContent.from(STORY_PART), TextContent.from(CRITERIA_PART), TextContent.from(POLICY_START), policy,
                TextContent.from(POLICY_END));
        assertThat(testSteps.lastMessage()).isEqualTo(storyContext);
        assertThat(creation.lastMessage().subList(0, 5)).isEqualTo(storyContext);
        assertThat(textOf(creation.lastMessage().getLast())).isEqualTo("## Test step sequences\n[]");
        verify(jira, times(1)).attachments("PROJ-1");
    }

    @Test
    void generate_shouldNameTheCriteriaLeftWithoutATestCase() {
        acceptanceCriteria.returning(new AcceptanceCriteria(null, CRITERIA, false));
        testSteps.returning(new TestStepSequences(null, List.of()));
        creation.returning(generated(testCase("First")));

        var summary = generator().generate(storySession());

        assertThat(summary).isEqualTo("""
                Extracted 2 acceptance criteria; generated test cases: DRAFT-1 (AC-1); \
                acceptance criteria without a test case: AC-2.""");
    }

    @Test
    void generate_shouldHandTheStepSequencesToTheCreationAsCamelCaseJson() {
        acceptanceCriteria.returning(new AcceptanceCriteria(null, CRITERIA, false));
        var step = new TestStep("Request a reset", List.of("user@example.com"), "A reset mail is sent");
        testSteps.returning(new TestStepSequences(null, List.of(new TestStepSequence("AC-1", List.of(step)))));
        creation.returning(generated(testCase("First")));

        generator().generate(storySession());

        assertThat(textOf(creation.lastMessage().getLast())).isEqualTo("""
                ## Test step sequences
                [{"acceptanceCriterionId":"AC-1","steps":[{"stepDescription":"Request a reset","testData":["user@example.com"],\
                "expectedResults":"A reset mail is sent"}]}]""");
    }

    @Test
    void generate_shouldFail_whenAnAgentReturnsNoResult() {
        acceptanceCriteria.returning(new IllegalStateException("provider down"));

        assertThatThrownBy(() -> generator().generate(storySession())).hasMessageContaining("provider down");
        assertThat(testSteps.messages()).isEmpty();
    }

    @Test
    void generate_shouldFailBeforeAnyTestStepIsGenerated_whenTheStoryHasNoTestableCriteria() {
        acceptanceCriteria.returning(new AcceptanceCriteria(null, List.of(), true));
        var session = storySession();

        assertThatThrownBy(() -> generator().generate(session)).isInstanceOf(IllegalStateException.class)
                .hasMessage("The user story PROJ-1 has no testable criteria: it states no acceptance criteria and none can be derived "
                        + "from its content and attachments");
        assertThat(testSteps.messages()).isEmpty();
        assertThat(creation.messages()).isEmpty();
        assertThat(session.testCases()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void generate_shouldKeepWhetherTheCriteriaWereDerived(boolean areDerived) {
        acceptanceCriteria.returning(new AcceptanceCriteria(null, CRITERIA, areDerived));
        generationReturning(testCase("First"), testCase("Second", "AC-2"));
        var session = storySession();

        generator().generate(session);

        assertThat(session.areCriteriaDerived()).isEqualTo(areDerived);
    }

    @Test
    void fix_shouldChangeNothing_withoutAFindingAtOrAboveTheThreshold() {
        var session = session("First");
        session.setFindings("DRAFT-1", List.of(finding("DRAFT-1", MODIFY, LOW, "A problem")));

        assertThat(generator().fix(session)).isEqualTo(NOTHING_TO_FIX);
        assertThat(fixer.messages()).isEmpty();
        assertThat(session.testCases().get("DRAFT-1")).isEqualTo(testCase("First"));
    }

    @Test
    void fix_shouldGiveTheFixerOnlyItsBlockingFindingsAndRelatedTestCases_andKeepThePreviousReview() {
        var session = session("First", "Second", "Third");
        var individual = List.of(finding("DRAFT-1", MODIFY, HIGH, "missing expected result"),
                finding("DRAFT-1", MODIFY, LOW, "imprecise name"));
        session.setFindings("DRAFT-1", individual);
        session.setSuiteFindings(List.of(finding("DRAFT-1", REMOVE_DUPLICATE_STEPS, MEDIUM, "repeats DRAFT-2", "DRAFT-2")));
        var before = session.testCases().get("DRAFT-1");
        fixer.returning(testCase("First fixed", "stale", List.of("AC-1")));

        var result = generator().fix(session);

        var message = fixer.lastMessage();
        assertThat(message.subList(0, 2)).containsExactly(TextContent.from(STORY_PART), TextContent.from(CRITERIA_PART));
        assertThat(textOf(message.get(2))).startsWith("## Test case to fix (ID DRAFT-1)\n{\"key\":null,").contains("\"name\":\"First\"")
                .contains("\"parentIssueKey\":\"PROJ-1\",\"acceptanceCriteriaIds\":[\"AC-1\"]}");
        assertThat(textOf(message.get(3))).startsWith("## Findings to resolve\n[")
                .contains("missing expected result", "repeats DRAFT-2")
                .contains("{\"ownerTestCaseId\":\"DRAFT-1\",\"action\":\"REMOVE_DUPLICATE_STEPS\"", "\"suggestedFix\":\"A fix\"",
                        "\"acceptanceCriterionId\":null,\"relatedTestCaseIds\":[\"DRAFT-2\"]}")
                .doesNotContain("imprecise name");
        assertThat(textOf(message.get(4))).isEqualTo("""
                ## Related test cases of the findings (context only)

                ### ID DRAFT-2
                Name: Second

                Objective: Summary of Second

                Preconditions:\s

                Acceptance criteria: AC-1""");
        assertThat(session.testCases().get("DRAFT-1").name()).isEqualTo("First fixed");
        assertThat(session.testCases().get("DRAFT-1").key()).isNull();
        assertThat(session.previousReviews()).containsExactly(Map.entry("DRAFT-1", new PreviousReview(before, individual)));
        assertThat(session.findings().get("DRAFT-1")).extracting(ReviewFinding::description).containsExactly("imprecise name");
        assertThat(session.suiteFindings()).isEmpty();
        assertThat(result).isEqualTo("Modified test cases: DRAFT-1; added: none; deleted: none; restored: none.");
    }

    @Test
    void fix_shouldGiveTheFixerNoOtherTestCase_whenItsFindingsNameNone() {
        var session = session("First", "Second");
        session.setFindings("DRAFT-1", List.of(finding("DRAFT-1", MODIFY, HIGH, "A problem")));
        fixer.returning(testCase("First fixed"));

        generator().fix(session);

        assertThat(fixer.lastMessage()).hasSize(4).noneMatch(part -> textOf(part).contains("DRAFT-2"));
    }

    @Test
    void fix_shouldDeleteATestCase_keepItForARestore_andGiveItToTheFixerThatMergesIt() {
        var session = session("First", "Second");
        var deletedFindings = List.of(finding("DRAFT-2", MODIFY, HIGH, "also wrong"));
        session.setFindings("DRAFT-2", deletedFindings);
        var deletion = finding("DRAFT-2", DELETE_TEST_CASE, HIGH, "covered by DRAFT-1", "DRAFT-1");
        session.setSuiteFindings(List.of(deletion, finding("DRAFT-1", MODIFY, HIGH, "take over DRAFT-2", "DRAFT-2")));
        var second = session.testCases().get("DRAFT-2");
        fixer.returning(testCase("First merged"));

        var result = generator().fix(session);

        assertThat(textOf(fixer.lastMessage().get(4)))
                .startsWith("## Related test cases of the findings (context only)\n\n### ID DRAFT-2 (deleted)\nName: Second\n");
        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1");
        assertThat(session.deletedTestCases())
                .containsExactly(Map.entry("DRAFT-2", new DeletedTestCase(second, deletedFindings, deletion, false)));
        assertThat(session.findings()).doesNotContainKey("DRAFT-2");
        assertThat(session.changedTestCaseIds()).doesNotContain("DRAFT-2");
        assertThat(result).isEqualTo("Modified test cases: DRAFT-1; added: none; deleted: DRAFT-2; restored: none.");
    }

    @Test
    void fix_shouldRestoreADeletedTestCaseThatAGapNames_withoutAFixerRun() {
        var session = session("First");
        var old = testCase("Old");
        var draftId = session.addDraft(old);
        session.delete(draftId, finding(draftId, DELETE_TEST_CASE, HIGH, "covered"), DELETED);
        session.setSuiteFindings(List.of(finding(null, ADD_TEST_CASE, HIGH, "AC-2 lost its coverage", draftId)));

        var result = generator().fix(session);

        assertThat(fixer.messages()).isEmpty();
        assertThat(testSteps.messages()).isEmpty();
        assertThat(session.testCases().get(draftId)).isSameAs(old);
        assertThat(session.deletedTestCases()).isEmpty();
        assertThat(session.changedTestCaseIds()).contains(draftId);
        assertThat(result).isEqualTo("Modified test cases: none; added: none; deleted: none; restored: DRAFT-2.");
    }

    @Test
    void fix_shouldNeverUndoADeletionOfTheSameReview() {
        var session = session("First", "Second");
        session.setSuiteFindings(List.of(finding("DRAFT-2", DELETE_TEST_CASE, HIGH, "redundant"),
                finding(null, ADD_TEST_CASE, HIGH, "AC-3 is not covered", "DRAFT-2")));
        generationReturning(testCase("Covers AC-3"));

        var result = generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1", "DRAFT-3");
        assertThat(session.deletedTestCases()).containsOnlyKeys("DRAFT-2");
        assertThat(result).isEqualTo("Modified test cases: none; added: DRAFT-3; deleted: DRAFT-2; restored: none.");
    }

    @Test
    void fix_shouldNotApplyADeletionThatWouldDeleteTheLastTestCase_andKeepItsFindingOpen_withoutAFixer() {
        var session = session("First", "Second");
        var lastDeletion = finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "Second verifies nothing the story requires");
        session.setSuiteFindings(List.of(finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "First verifies nothing the story requires"),
                lastDeletion));
        var result = new ArrayList<String>();

        var logged = loggedMessagesOf(TestCaseGenerator.class, () -> result.add(generator().fix(session)));

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-2");
        assertThat(session.findings().get("DRAFT-2")).containsExactly(lastDeletion);
        assertThat(session.suiteFindings()).isEmpty();
        assertThat(fixer.messages()).isEmpty();
        assertThat(result).containsExactly("Modified test cases: none; added: none; deleted: DRAFT-1; restored: none. Not deleted, so "
                + "that the set keeps its coverage: DRAFT-2.");
        assertThat(logged).filteredOn(message -> message.contains("is not applied")).singleElement().asString()
                .startsWith("The deletion of test case DRAFT-2 of PROJ-1 is not applied")
                .endsWith("Second verifies nothing the story requires");
    }

    @Test
    void fix_shouldNotDeleteTheCoverOfADuplicateThisFixDeleted_whenItsDeletionComesSecond() {
        var session = session("First", "Second", "Third");
        session.setSuiteFindings(List.of(finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "Second covers First", "DRAFT-2"),
                finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "Second verifies nothing the story requires")));

        generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-2", "DRAFT-3");
        assertThat(session.findings().get("DRAFT-2")).extracting(ReviewFinding::description)
                .containsExactly("Second verifies nothing the story requires");
    }

    @Test
    void fix_shouldKeepADeletionOpenInALaterFix_whenTheTestCaseCoveringItsTestCaseWasDeletedEarlier() {
        var session = session("First", "Second", "Third");
        session.delete("DRAFT-1", finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "Second covers First", "DRAFT-2"), DELETED);
        var keptOpen = finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "First covers Second", "DRAFT-1");
        session.keepOpen(keptOpen);

        generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-2", "DRAFT-3");
        assertThat(session.findings().get("DRAFT-2")).containsExactly(keptOpen);
    }

    @Test
    void fix_shouldDeleteATestCaseOnce_whenTwoFindingsDeleteIt() {
        var session = session("First", "Second");
        var firstDeletion = finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "First verifies nothing the story requires");
        session.setSuiteFindings(List.of(firstDeletion, finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "Second covers First", "DRAFT-2")));

        var result = generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-2");
        assertThat(session.changes()).containsExactly(new TestCaseChange("First", DELETED, firstDeletion.description()));
        assertThat(session.findings()).doesNotContainKey("DRAFT-2");
        assertThat(result).isEqualTo("Modified test cases: none; added: none; deleted: DRAFT-1; restored: none.");
    }

    @Test
    void fix_shouldKeepOpenOnlyFindingsOfTestCasesStillInTheDesign_whenAKeptDeletionIsRepeated() {
        var session = session("First", "Second");
        var keptOpen = finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "Second verifies nothing the story requires");
        session.keepOpen(keptOpen);
        session.setSuiteFindings(List.of(keptOpen, finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "First verifies nothing either")));

        var result = generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1");
        assertThat(session.findings().get("DRAFT-1")).extracting(ReviewFinding::description)
                .containsExactly("First verifies nothing either");
        assertThat(result).isEqualTo("Modified test cases: none; added: none; deleted: DRAFT-2; restored: none. Not deleted, so that the "
                + "set keeps its coverage: DRAFT-1.");
    }

    @ParameterizedTest(name = "cover deleted {0}")
    @ValueSource(strings = {"in this fix", "in an earlier fix"})
    void fix_shouldNotDeleteATestCaseWhoseCoverIsDeleted(String when) {
        var session = session("First", "Second", "Third");
        var unneeded = finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "First verifies nothing the story requires");
        var covered = finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "First covers Second", "DRAFT-1");
        if (when.equals("in this fix")) {
            session.setSuiteFindings(List.of(unneeded, covered));
        } else {
            session.delete("DRAFT-1", unneeded, DELETED);
            session.setSuiteFindings(List.of(covered));
        }

        var result = generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-2", "DRAFT-3");
        assertThat(session.findings().get("DRAFT-2")).containsExactly(covered);
        assertThat(result).endsWith("Not deleted, so that the set keeps its coverage: DRAFT-2.");
    }

    @Test
    void fix_shouldKeepARepeatedDeletionOpenOnce_whenItStillCannotBeApplied() {
        var session = session("First");
        var lastDeletion = finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "First verifies nothing the story requires");
        session.keepOpen(lastDeletion);
        session.setSuiteFindings(List.of(lastDeletion));
        var result = new ArrayList<String>();

        var logged = loggedMessagesOf(TestCaseGenerator.class, () -> result.add(generator().fix(session)));

        assertThat(session.findings().get("DRAFT-1")).containsExactly(lastDeletion);
        assertThat(result.getFirst()).endsWith("Not deleted, so that the set keeps its coverage: DRAFT-1.");
        assertThat(logged).filteredOn(message -> message.contains("is not applied")).hasSize(1);
    }

    @Test
    void fix_shouldKeepNoDeletionOpen_forATestCaseThatAnotherDeletionRemoved() {
        var session = session("First", "Second", "Third");
        session.setSuiteFindings(List.of(finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "First verifies nothing the story requires"),
                finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "First covers Second", "DRAFT-1"),
                finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "Third covers Second", "DRAFT-3")));

        var result = generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-3");
        assertThat(session.findings()).doesNotContainKey("DRAFT-2");
        assertThat(result).isEqualTo("Modified test cases: none; added: none; deleted: DRAFT-1, DRAFT-2; restored: none.");
    }

    @Test
    void fix_shouldNotDeleteATestCaseCoveringOneThisFixDeleted() {
        var session = session("First", "Second", "Third");
        session.setSuiteFindings(List.of(finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "Second covers First", "DRAFT-2"),
                finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "First covers Second", "DRAFT-1")));

        generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-2", "DRAFT-3");
        assertThat(session.findings().get("DRAFT-2")).extracting(ReviewFinding::description).containsExactly("First covers Second");
    }

    @Test
    void fix_shouldApplyEveryDeletionForExistingCoverage_evenWhenItDeletesEveryTestCase() {
        var session = coveredByAnExistingTestCase(session("First", "Second"), "DRAFT-1", "DRAFT-2");
        session.setSuiteFindings(List.of(finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "PROJ-T9 covers First", "PROJ-T9"),
                finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "PROJ-T9 covers Second", "PROJ-T9")));

        var result = generator().fix(session);

        assertThat(session.testCases()).isEmpty();
        assertThat(session.deletedTestCases().values()).allMatch(DeletedTestCase::coveredByExisting);
        assertThat(result).isEqualTo("Modified test cases: none; added: none; deleted: DRAFT-1, DRAFT-2; restored: none.");
    }

    @Test
    void fix_shouldApplyTheDeletionsForExistingCoverageFirst_soThatAnotherDeletionDoesNotEmptyTheSet() {
        var session = coveredByAnExistingTestCase(session("First", "Second"), "DRAFT-2");
        session.setSuiteFindings(List.of(finding("DRAFT-1", DELETE_TEST_CASE, CRITICAL, "First verifies nothing the story requires"),
                finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "PROJ-T9 covers Second", "PROJ-T9")));

        generator().fix(session);

        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1");
        assertThat(session.deletedTestCases()).containsOnlyKeys("DRAFT-2");
    }

    @Test
    void fix_shouldRecordAMergedTestCaseAsMerged_andAnotherDeletedOneAsDeleted() {
        var session = session("First", "Second", "Third");
        var mergedAway = finding("DRAFT-2", DELETE_TEST_CASE, CRITICAL, "First covers Second in part", "DRAFT-1");
        var unneeded = finding("DRAFT-3", DELETE_TEST_CASE, CRITICAL, "Third verifies nothing the story requires");
        session.setSuiteFindings(List.of(mergedAway, finding("DRAFT-1", MODIFY, CRITICAL, "Take over Second", "DRAFT-2"), unneeded));
        fixer.returning(testCase("First merged"));

        generator().fix(session);

        assertThat(session.changes()).containsExactly(new TestCaseChange("Second", MERGED, mergedAway.description()),
                new TestCaseChange("Third", DELETED, unneeded.description()));
    }

    @Test
    void fix_shouldGenerateTheMissingTestCasesTogether_asTheFirstOnes_notByTheFixer() {
        var session = session("First", "Second");
        var gaps = List.of(finding(null, ADD_TEST_CASE, HIGH, "AC-3 is not covered"),
                finding(null, ADD_TEST_CASE, HIGH, "AC-4 is not covered"));
        session.setSuiteFindings(gaps);
        generationReturning(testCase("Covers AC-3"), testCase("Covers AC-4"));

        var result = generator().fix(session);

        assertThat(fixer.messages()).isEmpty();
        var stepsMessage = testSteps.lastMessage();
        assertThat(stepsMessage.subList(0, 2)).containsExactly(TextContent.from(STORY_PART), TextContent.from(CRITERIA_PART));
        assertThat(textOf(stepsMessage.get(2))).isEqualTo("## Findings which describe missing test cases\n%s"
                .formatted(JsonMappers.toJson(gaps)));
        assertThat(textOf(stepsMessage.get(3))).isEqualTo("""
                ## Existing test cases (context only)

                ### ID DRAFT-1
                Name: First

                Objective: Summary of First

                Preconditions:\s

                Acceptance criteria: AC-1

                ### ID DRAFT-2
                Name: Second

                Objective: Summary of Second

                Preconditions:\s

                Acceptance criteria: AC-1""");
        assertThat(creation.lastMessage().subList(0, 4)).isEqualTo(stepsMessage);
        assertThat(textOf(creation.lastMessage().getLast())).startsWith("## Test step sequences\n");
        assertThat(result).isEqualTo("Modified test cases: none; added: DRAFT-3, DRAFT-4; deleted: none; restored: none.");
    }

    @Test
    void fix_shouldLeaveTheSessionUnchanged_whenAFixerFails_soThatARepeatedFixRestoresWithoutANewTestCase() {
        var session = session("First", "Second");
        var restorable = session.addDraft(testCase("Old"));
        session.delete(restorable, finding(restorable, DELETE_TEST_CASE, HIGH, "covered"), DELETED);
        session.setFindings("DRAFT-1", List.of(finding("DRAFT-1", MODIFY, HIGH, "A problem")));
        session.setSuiteFindings(List.of(finding("DRAFT-2", DELETE_TEST_CASE, HIGH, "redundant"),
                finding(null, ADD_TEST_CASE, HIGH, "AC-2 lost its coverage", restorable)));
        var before = stateOf(session);
        fixer.returning(new IllegalStateException("provider down"), testCase("First fixed"));

        assertThatThrownBy(() -> generator().fix(session)).hasMessageContaining("provider down");

        assertThat(stateOf(session)).isEqualTo(before);
        var result = generator().fix(session);
        assertThat(testSteps.messages()).isEmpty();
        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1", restorable);
        assertThat(session.deletedTestCases()).containsOnlyKeys("DRAFT-2");
        assertThat(result).isEqualTo("Modified test cases: DRAFT-1; added: none; deleted: DRAFT-2; restored: DRAFT-3.");
    }

    @Test
    void fix_shouldFindNothingLeftToFix_whenRepeated() {
        var session = session("First");
        var low = finding("DRAFT-1", MODIFY, LOW, "imprecise name");
        session.setFindings("DRAFT-1", List.of(finding("DRAFT-1", MODIFY, HIGH, "A problem"), low));
        session.setSuiteFindings(List.of(finding(null, ADD_TEST_CASE, HIGH, "AC-3 is not covered")));
        fixer.returning(testCase("First fixed"));
        generationReturning(testCase("Covers AC-3"));
        var generator = generator();

        generator.fix(session);
        var repeated = generator.fix(session);

        assertThat(repeated).isEqualTo(NOTHING_TO_FIX);
        assertThat(fixer.messages()).hasSize(1);
        assertThat(creation.messages()).hasSize(1);
        assertThat(session.testCases()).containsOnlyKeys("DRAFT-1", "DRAFT-2");
        assertThat(session.findings()).containsExactly(Map.entry("DRAFT-1", List.of(low)));
        assertThat(session.suiteFindings()).isEmpty();
    }

    @Test
    void fix_shouldRunTheFirstFixerAlone_andTheOthersTogether() {
        var session = session("First", "Second", "Third");
        Stream.of("DRAFT-1", "DRAFT-2", "DRAFT-3").forEach(id -> session.setFindings(id, List.of(finding(id, MODIFY, HIGH, "A problem"))));
        var events = Collections.synchronizedList(new ArrayList<String>());
        var othersStarted = new CountDownLatch(2);
        fixer.respondingWith(message -> {
            var testCaseId = textOf(message.get(2)).split("\\(ID ")[1].split("\\)")[0];
            events.add("start %s".formatted(testCaseId));
            if (!testCaseId.equals("DRAFT-1")) {
                othersStarted.countDown();
                awaitOrFail(othersStarted);
            }
            events.add("end %s".formatted(testCaseId));
            return testCase("Fixed %s".formatted(testCaseId));
        });

        generator().fix(session);

        assertThat(events.subList(0, 2)).containsExactly("start DRAFT-1", "end DRAFT-1");
        assertThat(events.subList(2, 4)).containsExactlyInAnyOrder("start DRAFT-2", "start DRAFT-3");
        assertThat(session.testCases().values()).extracting(DesignedTestCase::name)
                .containsExactly("Fixed DRAFT-1", "Fixed DRAFT-2", "Fixed DRAFT-3");
    }

    @Test
    void generate_shouldAddTheReworkedTestCases_withTheNoteOfEach_andNameTheFailedReworksInTheSummary() {
        acceptanceCriteria.returning(new AcceptanceCriteria(null, CRITERIA, false));
        generationReturning(testCase("First"), testCase("Second", "AC-2"));
        var refiner = new RenamingRefiner("Second");
        var session = storySession();

        var summary = generator(refiner).generate(session);

        assertThat(refiner.kept).containsExactly(Set.of());
        assertThat(refiner.received).containsExactly(List.of("First", "Second"));
        assertThat(session.testCases().values()).extracting(DesignedTestCase::name).containsExactly("Reworked First", "Reworked Second");
        assertThat(session.refinementNote("DRAFT-1")).contains(new FixedNote(false, "section", "note of First"));
        assertThat(session.refinementNote("DRAFT-2")).contains(new FixedNote(true, "section", "note of Second"));
        assertThat(summary).isEqualTo("""
                Extracted 2 acceptance criteria; generated test cases: DRAFT-1 (AC-1), DRAFT-2 (AC-2); \
                acceptance criteria without a test case: none. Rework failed for DRAFT-2.""");
    }

    @Test
    void fix_shouldKeepAFixedTestCaseWhoseNoteStays_andReworkTheOtherFixedAndTheAddedTestCases() {
        var session = session("First", "Second");
        var kept = new FixedNote(false, "section", "kept note", true);
        session.setRefinementNote("DRAFT-1", kept);
        session.setRefinementNote("DRAFT-2", new FixedNote(false, "section", "replaced note"));
        Stream.of("DRAFT-1", "DRAFT-2").forEach(id -> session.setFindings(id, List.of(finding(id, MODIFY, HIGH, "A problem"))));
        session.setSuiteFindings(List.of(finding(null, ADD_TEST_CASE, HIGH, "AC-3 is not covered")));
        fixer.respondingWith(message -> testCase("Fixed %s".formatted(textOf(message.get(2)).split("\\(ID ")[1].split("\\)")[0])));
        generationReturning(testCase("Covers AC-3"));
        var refiner = new RenamingRefiner("Covers AC-3");

        var result = generator(refiner).fix(session);

        assertThat(refiner.kept).containsExactly(Set.of(0));
        assertThat(refiner.received).containsExactly(List.of("Fixed DRAFT-1", "Fixed DRAFT-2", "Covers AC-3"));
        assertThat(session.testCases().values()).extracting(DesignedTestCase::name)
                .containsExactly("Fixed DRAFT-1", "Reworked Fixed DRAFT-2", "Reworked Covers AC-3");
        assertThat(session.refinementNote("DRAFT-1")).contains(kept);
        assertThat(session.refinementNote("DRAFT-2")).contains(new FixedNote(false, "section", "note of Fixed DRAFT-2"));
        assertThat(session.refinementNote("DRAFT-3")).contains(new FixedNote(true, "section", "note of Covers AC-3"));
        assertThat(result).isEqualTo("""
                Modified test cases: DRAFT-1, DRAFT-2; added: DRAFT-3; deleted: none; restored: none. Rework failed for DRAFT-3.""");
    }

    // Reworks every test case but the kept ones by renaming it, notes each with a note that fails for the given names, and records its calls.
    private static final class RenamingRefiner implements Refiner {
        private final Set<String> failing;
        private final List<Set<Integer>> kept = new ArrayList<>();
        private final List<List<String>> received = new ArrayList<>();

        private RenamingRefiner(String... failing) {
            this.failing = Set.of(failing);
        }

        @Override
        public @NotNull Refined refine(@NotNull DesignSession session, @NotNull List<Content> context,
                                       @NotNull List<DesignedTestCase> testCases, @NotNull Set<Integer> kept) {
            this.kept.add(kept);
            received.add(testCases.stream().map(DesignedTestCase::name).toList());
            var reworked = new ArrayList<DesignedTestCase>();
            var notes = new HashMap<Integer, RefinementNote>();
            for (int index = 0; index < testCases.size(); index++) {
                var testCase = testCases.get(index);
                if (kept.contains(index)) {
                    reworked.add(testCase);
                } else {
                    reworked.add(testCase("Reworked %s".formatted(testCase.name()), null, testCase.acceptanceCriteriaIds()));
                    notes.put(index, new FixedNote(failing.contains(testCase.name()), "section", "note of %s".formatted(testCase.name())));
                }
            }
            return new Refined(reworked, notes);
        }

        @Override
        public @NotNull String failureNote(@NotNull List<String> testCaseIds) {
            return " Rework failed for %s.".formatted(String.join(", ", testCaseIds));
        }
    }

    private TestCaseGenerator generator() {
        return generator(null);
    }

    private TestCaseGenerator generator(@Nullable Refiner refiner) {
        var agents = new GenerationAgents(acceptanceCriteriaAgent, testStepsAgent, creationAgent, fixerAgent);
        return new TestCaseGenerator(agents, new StoryContext(jira), refiner, MEDIUM, budgetManager);
    }

    private void generationReturning(DesignedTestCase... testCases) {
        testSteps.returning(new TestStepSequences(null, List.of()));
        creation.returning(generated(testCases));
    }

    private static DesignSession storySession() {
        var session = new DesignSession("PROJ-1");
        session.setStoryContent("Story content");
        session.setAttachments(attachments(Map.of()));
        return session;
    }

    private static DesignSession session(String... names) {
        var designSession = storySession();
        designSession.setStoryId(10);
        designSession.setAcceptanceCriteria(CRITERIA);
        Stream.of(names).forEach(name -> designSession.addDraft(testCase(name)));
        return designSession;
    }

    private record SessionState(Map<String, DesignedTestCase> testCases, Map<String, DeletedTestCase> deleted,
                                Map<String, List<ReviewFinding>> findings, List<ReviewFinding> suiteFindings, List<String> changed,
                                Map<String, PreviousReview> previousReviews, List<TestCaseChange> changes) {
    }

    private static DesignSession coveredByAnExistingTestCase(DesignSession session, String... testCaseIds) {
        for (var testCaseId : testCaseIds) {
            session.setDuplicateCheck(testCaseId, new DuplicateCheck(List.of(new OverlappingTestCase("PROJ-T9", "Both log in.", true))));
        }
        return session;
    }

    private static SessionState stateOf(DesignSession session) {
        return new SessionState(Map.copyOf(session.testCases()), Map.copyOf(session.deletedTestCases()), Map.copyOf(session.findings()),
                session.suiteFindings(), List.copyOf(session.changedTestCaseIds()), Map.copyOf(session.previousReviews()),
                List.copyOf(session.changes()));
    }

    private static SequencedMap<String, Content> attachments(Map<String, Content> attachments) {
        return Collections.unmodifiableSequencedMap(new LinkedHashMap<>(attachments));
    }

    private static GeneratedTestCases generated(DesignedTestCase... testCases) {
        return new GeneratedTestCases(null, List.of(testCases));
    }

    private static DesignedTestCase testCase(String name) {
        return testCase(name, "AC-1");
    }

    private static DesignedTestCase testCase(String name, String criterionId) {
        return testCase(name, null, List.of(criterionId));
    }

    private static DesignedTestCase testCase(String name, String key, List<String> criteriaIds) {
        return new DesignedTestCase(key, List.of(), name, "Summary of %s".formatted(name), "", null, List.of(), "PROJ-1", criteriaIds);
    }

    private static ReviewFinding finding(String owner, FindingAction action, FindingSeverity severity, String description,
                                         String... related) {
        return new ReviewFinding(owner, action, severity, COVERAGE_GAP.name(), description, "A fix", null, List.of(related));
    }

    private static String textOf(Content content) {
        return content instanceof TextContent text ? text.text() : content.toString();
    }

    private static void awaitOrFail(CountDownLatch latch) {
        try {
            if (!latch.await(5, SECONDS)) {
                throw new IllegalStateException("The other fixers did not run at the same time");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Nested
    class KnownCriteriaResultToolTests {
        private final DesignSession session = sessionWithCriteria("AC-2", "AC-1");

        @Test
        void returnGeneratedTestCases_shouldReturnTestCasesTracingOnlyToKnownCriteria_afterTheFirstReview() {
            var generated = new GeneratedTestCases(null, List.of(testCase("AC-1"), testCase("AC-1", "AC-2")));
            session.setIteration(1);

            assertThat(new KnownCriteriaResultTool.Creation(session).returnGeneratedTestCases(generated)).isSameAs(generated);
        }

        @Test
        void returnGeneratedTestCases_shouldReturnOneTestCasePerCriterion_beforeTheFirstReview() {
            var generated = new GeneratedTestCases(null, List.of(testCase("AC-1"), testCase("AC-2")));

            assertThat(new KnownCriteriaResultTool.Creation(session).returnGeneratedTestCases(generated)).isSameAs(generated);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("setsBreakingOneTestCasePerCriterion")
        void returnGeneratedTestCases_shouldSendTheResultBack_beforeTheFirstReview(String generatedSet, List<DesignedTestCase> testCases,
                                                                                   String reasons) {
            var generated = new GeneratedTestCases(null, testCases);

            assertThatThrownBy(() -> new KnownCriteriaResultTool.Creation(session).returnGeneratedTestCases(generated))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("Every acceptance criterion needs exactly one test case. %s".formatted(reasons));
        }

        static Stream<Arguments> setsBreakingOneTestCasePerCriterion() {
            return Stream.of(
                    Arguments.of("a criterion without a test case", List.of(testCase("AC-1")),
                            "The acceptance criteria [AC-2] have no test case."),
                    Arguments.of("two test cases for a criterion and none for the other", List.of(testCase("AC-1"), testCase("AC-1")),
                            "The acceptance criteria [AC-2] have no test case. "
                                    + "The acceptance criteria [AC-1] have more than one test case."),
                    Arguments.of("a test case for two criteria", List.of(testCase("AC-1", "AC-2")),
                            "The test case 'Name' verifies [AC-1, AC-2], but must verify exactly one acceptance criterion."),
                    Arguments.of("a test case without a criterion", List.of(testCase("AC-1"), testCase("AC-2"), testCase()),
                            "The test case 'Name' verifies [], but must verify exactly one acceptance criterion."),
                    Arguments.of("no test case", List.<DesignedTestCase>of(), "The acceptance criteria [AC-2, AC-1] have no test case."));
        }

        @Test
        void returnGeneratedTestCases_shouldSendTheResultBack_namingTheUnknownAndTheKnownCriteriaSorted() {
            var generated = new GeneratedTestCases(null, List.of(testCase("AC-9", "AC-1"), testCase("AC-3")));

            assertThatThrownBy(() -> new KnownCriteriaResultTool.Creation(session).returnGeneratedTestCases(generated))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("Unknown acceptance criteria IDs [AC-3, AC-9]; use only [AC-1, AC-2].");
        }

        @Test
        void returnFixedTestCase_shouldSendTheTestCaseBack_whenItTracesToAnUnknownCriterion() {
            var fix = new KnownCriteriaResultTool.Fix(session);
            var known = testCase("AC-2");

            assertThat(fix.returnFixedTestCase(known)).isSameAs(known);
            assertThatThrownBy(() -> fix.returnFixedTestCase(testCase("AC-1", "AC-7"))).hasMessageContaining("[AC-7]");
        }

        @Test
        void returnFixedTestCase_shouldReturnTheTestCase_whenEveryStepHasItsOwnTestDataAndExpectedResult() {
            var fixed = testCaseWithSteps(new TestStep("Submit the form", List.of("Email: a@example.com"), "The form is sent"),
                    new TestStep("Open the inbox", List.of(), "The mail is shown"));

            assertThat(new KnownCriteriaResultTool.Fix(session).returnFixedTestCase(fixed)).isSameAs(fixed);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("incompleteSteps")
        void returnFixedTestCase_shouldSendTheTestCaseBack_whenAStepIsIncomplete(String incompleteStep, TestStep step, String reason) {
            var fixed = testCaseWithSteps(new TestStep("Submit the form", List.of(), "The form is sent"), step);

            assertThatThrownBy(() -> new KnownCriteriaResultTool.Fix(session).returnFixedTestCase(fixed))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("Every test step needs its action alone in its description, its test data in its test data and at least "
                            + "one expected result in its expected results. %s".formatted(reason));
        }

        static Stream<Arguments> incompleteSteps() {
            return Stream.of(
                    Arguments.of("no expected result", new TestStep("Open the inbox", List.of(), " "),
                            "Step 2 of the test case 'Name' has no expected result."),
                    Arguments.of("the whole step in the description",
                            new TestStep("Action: Open the inbox; Data: ; Expected: The mail is shown", List.of(), "The mail is shown"),
                            "Step 2 of the test case 'Name' has its whole step in its description."),
                    Arguments.of("only the leading action label", new TestStep("Action: Open the inbox", List.of(), "The mail is shown"),
                            "Step 2 of the test case 'Name' has its whole step in its description."),
                    Arguments.of("only an inner expected label",
                            new TestStep("Open the inbox. Expected: the mail is shown", List.of(), "The mail is shown"),
                            "Step 2 of the test case 'Name' has its whole step in its description."),
                    Arguments.of("a lower-case action label after blanks",
                            new TestStep("  action: open the inbox", List.of(), "The mail is shown"),
                            "Step 2 of the test case 'Name' has its whole step in its description."),
                    Arguments.of("the whole step in the description, nothing else",
                            new TestStep("Action: Open the inbox; Data: Email: a@example.com; Expected: The mail is shown", List.of(), ""),
                            "Step 2 of the test case 'Name' has no expected result. "
                                    + "Step 2 of the test case 'Name' has its whole step in its description."));
        }

        @Test
        void returnGeneratedTestCases_shouldSendTheResultBack_whenAStepHasNoExpectedResult() {
            var generated = new GeneratedTestCases(null, List.of(testCase("AC-1"), testCaseWithSteps(new TestStep("Pay", List.of(), null))));
            session.setIteration(1);

            assertThatThrownBy(() -> new KnownCriteriaResultTool.Creation(session).returnGeneratedTestCases(generated))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessageEndingWith("Step 1 of the test case 'Name' has no expected result.");
        }

        @Test
        void resultTools_shouldAskForTheResult_whenTheModelSentNone() {
            assertThatThrownBy(() -> new KnownCriteriaResultTool.Creation(session).returnGeneratedTestCases(null))
                    .isInstanceOf(ToolExecutionException.class).hasMessageContaining("missing");
            assertThatThrownBy(() -> new KnownCriteriaResultTool.Fix(session).returnFixedTestCase(null))
                    .isInstanceOf(ToolExecutionException.class).hasMessageContaining("missing");
        }

        private static DesignSession sessionWithCriteria(String... ids) {
            var designSession = new DesignSession("PROJ-1");
            designSession.setAcceptanceCriteria(List.of(ids).stream().map(id -> new AcceptanceCriterion(id, "Criterion", "")).toList());
            return designSession;
        }

        private static DesignedTestCase testCase(String... criteriaIds) {
            return new DesignedTestCase(null, List.of(), "Name", "Summary", "", null, List.of(), "PROJ-1", List.of(criteriaIds));
        }

        private static DesignedTestCase testCaseWithSteps(TestStep... steps) {
            return new DesignedTestCase(null, List.of(), "Name", "Summary", "", null, List.of(steps), "PROJ-1", List.of("AC-2"));
        }
    }
}
