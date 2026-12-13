// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.guardrail.OutputGuardrailException;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.agents.AgentScript;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.agents.ClassificationAgent;
import org.quaia.agents.ClassificationAgent.ClassifiedTestCases;
import org.quaia.core.dto.TestCaseDesignResult;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChange;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.core.clients.testmanagement.ZephyrClient;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.utils.JsonMappers;
import org.quaia.design.DesignPublisher;
import org.quaia.design.DesignSession;
import org.quaia.design.DesignSession.Completion;
import org.quaia.design.DesignSession.DuplicateCheck;
import org.quaia.design.PublishFailure;
import org.quaia.design.PublishFailure.Write;
import org.quaia.dto.ReviewFinding;
import org.quaia.dto.ReviewFinding.FindingSeverity;
import org.quaia.generation.TestCaseGenerator;
import org.quaia.review.TestCaseReviewer;
import org.quaia.tools.DesignTools.ClassificationTools;
import org.quaia.tools.DesignTools.DesignResultTool;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.DELETED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.MERGED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.RESTORED;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TIMEOUT;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.dto.DesignFixtures.finding;
import static org.quaia.dto.DesignFixtures.testCase;
import static org.quaia.dto.ReviewFinding.FindingAction.ADD_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingCategory.COVERAGE_GAP;
import static org.quaia.dto.ReviewFinding.FindingCategory.DUPLICATE_COVERAGE;
import static org.quaia.dto.ReviewFinding.FindingCategory.UNNEEDED_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingSeverity.CRITICAL;
import static org.quaia.dto.ReviewFinding.FindingSeverity.HIGH;
import static org.quaia.dto.ReviewFinding.FindingSeverity.LOW;
import static org.quaia.dto.ReviewFinding.FindingSeverity.MEDIUM;
import static org.quaia.review.ReviewFixtures.duplicateCheckException;

@ExtendWith(MockitoExtension.class)
class DesignToolsTest {
    private static final String STORY_KEY = "PROJ-1";

    @Mock
    private TestCaseGenerator generator;
    @Mock
    private TestCaseReviewer reviewer;
    @Mock
    private ZephyrClient client;
    @Mock
    private TestCaseDesignAgentConfig config;
    private final ClassificationAgent classificationAgent = mock(ClassificationAgent.class, CALLS_REAL_METHODS);
    private final AgentScript classification = new AgentScript();
    private final List<List<String>> classifiedKeys = new CopyOnWriteArrayList<>();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private DesignSession session = new DesignSession(STORY_KEY);

    @BeforeEach
    void setUp() {
        lenient().when(config.getMaxIterations()).thenReturn(4);
        lenient().when(config.getFixMinSeverity()).thenReturn(FindingSeverity.MEDIUM);
        lenient().doAnswer(invocation -> classification.answer(invocation.getArgument(0))).when(classificationAgent).classify(anyList());
        classification.returning(new ClassifiedTestCases(null, List.of()));
    }

    private DesignTools tools() {
        return new DesignTools(session, generator, reviewer, new DesignPublisher(() -> client), keys -> {
            classifiedKeys.add(keys);
            calls.add("classify %s".formatted(keys));
            return classificationAgent;
        }, config);
    }

    private static void assertSentBack(Runnable call, String message) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ToolExecutionException.class,
                e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR)).hasMessageContaining(message);
    }

    private static void assertEndsTheRun(Runnable call, String message) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ToolExecutionException.class,
                e -> assertThat(e.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR)).hasMessageContaining(message);
    }

    private void generated() {
        session.setStoryContent("{}");
        session.addDraft(testCase("First"));
    }

    @Nested
    class Generation {
        @Test
        void generateTestCases_shouldGenerateOnce() {
            when(generator.generate(session)).thenAnswer(_ -> {
                session.addDraft(testCase("First"));
                return "Generated DRAFT-1 (AC-1).";
            });
            var tools = tools();

            assertThat(tools.generateTestCases()).isEqualTo("Generated DRAFT-1 (AC-1).");
            assertSentBack(tools::generateTestCases, "The test cases are already generated; review them next.");

            verify(generator).generate(session);
        }

        @Test
        void generateTestCases_shouldEndTheRun_whenTheGenerationFails() {
            when(generator.generate(session)).thenThrow(new IllegalStateException("model unavailable"));

            assertEndsTheRun(tools()::generateTestCases, "model unavailable");
            assertThat(session.endingFailure())
                    .hasValueSatisfying(failure -> assertThat(failure).hasMessageContaining("model unavailable"));
        }
    }

    @Nested
    class Review {
        @Test
        void reviewTestCases_shouldCheckDuplicatesBeforeTheReviews_andConverge_whenNoFindingBlocks() {
            generated();
            reviewing(List.of(finding("DRAFT-1", LOW)));

            var result = tools().reviewTestCases();

            assertThat(result).isEqualTo("Finished (converged); publish next.");
            assertThat(session.iteration()).isEqualTo(1);
            assertThat(session.stopReason()).hasValue(DesignStopReason.CONVERGED);
            var order = inOrder(reviewer);
            order.verify(reviewer).checkDuplicates(session);
            order.verify(reviewer).reviewChanged(session);
            order.verify(reviewer).reviewSet(session);
        }

        @Test
        void reviewTestCases_shouldAskToReviewAgainWithoutReviewing_whenTheDuplicateCheckFails() {
            generated();
            doThrow(duplicateCheckFailure()).when(reviewer).checkDuplicates(session);

            assertSentBack(tools()::reviewTestCases,
                    "The duplicate check of PROJ-1 failed. Review the test cases again to repeat the failed checks.");

            verify(reviewer, never()).reviewChanged(any());
            assertThat(session.iteration()).isZero();
            assertThat(session.endingFailure()).as("a failure the model can retry ends nothing").isEmpty();
        }

        @Test
        void reviewTestCases_shouldEndTheRun_whenTheDuplicateCheckFailsOtherwise() {
            generated();
            doThrow(new IllegalStateException("vector store misconfigured")).when(reviewer).checkDuplicates(session);

            assertEndsTheRun(tools()::reviewTestCases, "vector store misconfigured");
            verify(reviewer, never()).reviewChanged(any());
        }

        @Test
        void reviewTestCases_shouldReviewTheEmptySet_thatTheFixLeftAfterDeletingEveryTestCase() {
            session.setIteration(1);
            session.countFix();

            var result = tools().reviewTestCases();

            assertThat(result).isEqualTo("Finished (converged); publish next.");
            verify(reviewer).reviewSet(session);
        }

        static Stream<Arguments> severitiesOfEachRound() {
            return Stream.of(
                    Arguments.of("fewer critical, more high", List.of(List.of(CRITICAL), List.of(HIGH, HIGH, HIGH)), null),
                    Arguments.of("same critical, fewer high, more medium", List.of(List.of(CRITICAL, HIGH, HIGH),
                            List.of(CRITICAL, HIGH, MEDIUM, MEDIUM, MEDIUM)), null),
                    Arguments.of("more high, fewer medium", List.of(List.of(HIGH, MEDIUM), List.of(HIGH, HIGH)),
                            DesignStopReason.NO_PROGRESS),
                    Arguments.of("more critical, fewer high", List.of(List.of(HIGH, HIGH), List.of(CRITICAL)),
                            DesignStopReason.NO_PROGRESS),
                    Arguments.of("no count changed", List.of(List.of(CRITICAL, MEDIUM), List.of(MEDIUM, CRITICAL)),
                            DesignStopReason.NO_PROGRESS),
                    Arguments.of("low findings do not block", List.of(List.of(HIGH), List.of(LOW, LOW)), DesignStopReason.CONVERGED));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("severitiesOfEachRound")
        void reviewTestCases_shouldDecideProgressByTheMostSevereBlockingCountThatChanged(String variant,
                List<List<FindingSeverity>> rounds, @Nullable DesignStopReason finalReason) {
            generated();
            when(config.getMaxIterations()).thenReturn(5);
            // The last round repeated: no progress, so the second round alone decides whether there were two such rounds in a row.
            var remainingRounds = Stream.concat(rounds.stream(), Stream.of(rounds.getLast())).iterator();
            doAnswer(_ -> {
                session.setFindings("DRAFT-1", remainingRounds.next().stream().map(severity -> finding("DRAFT-1", severity)).toList());
                session.clearChangedTestCaseIds();
                return null;
            }).when(reviewer).reviewChanged(session);
            fixingByReplacement();
            var tools = tools();

            tools.reviewTestCases();
            tools.fixTestCases();
            tools.reviewTestCases();
            if (session.stopReason().isEmpty()) {
                tools.fixTestCases();
                tools.reviewTestCases();
            }

            assertThat(session.stopReason()).isEqualTo(Optional.ofNullable(finalReason));
        }

        @Test
        void reviewTestCases_shouldGoOnUntilTheIterationLimit_whichTakesPrecedenceOverNoProgress() {
            generated();
            when(config.getMaxIterations()).thenReturn(2);
            reviewing(List.of(finding("DRAFT-1", HIGH)));
            fixingByReplacement();
            var tools = tools();

            var first = tools.reviewTestCases();
            var fixed = tools.fixTestCases();
            var second = tools.reviewTestCases();

            assertThat(first).isEqualTo("Review iteration 1: 1 blocking finding(s); fix next.");
            assertThat(fixed).isEqualTo("fixed");
            assertThat(second).isEqualTo("Finished (iteration_limit); publish next.");
            assertThat(List.of(session.iteration(), session.fixes())).containsExactly(2, 1);
            assertThat(session.stopReason()).hasValue(DesignStopReason.ITERATION_LIMIT);
            verify(generator).fix(session);
        }

        static Stream<Arguments> blockingCounts() {
            return Stream.of(
                    Arguments.of(List.of(2, 2, 2), DesignStopReason.NO_PROGRESS),
                    Arguments.of(List.of(1, 2, 2), DesignStopReason.NO_PROGRESS),
                    Arguments.of(List.of(2, 1, 1, 1), DesignStopReason.NO_PROGRESS),
                    Arguments.of(List.of(1, 2, 1, 1, 1), DesignStopReason.NO_PROGRESS),
                    Arguments.of(List.of(2, 3, 0), DesignStopReason.CONVERGED),
                    Arguments.of(List.of(2, 0), DesignStopReason.CONVERGED));
        }

        @ParameterizedTest
        @MethodSource("blockingCounts")
        void reviewTestCases_shouldStopWithoutProgress_whenTheBlockingFindingsDoNotFallInTwoReviewsInARow(List<Integer> counts,
                                                                                                          DesignStopReason finalReason) {
            generated();
            when(config.getMaxIterations()).thenReturn(6);
            Iterator<Integer> remainingCounts = counts.iterator();
            doAnswer(_ -> {
                var count = remainingCounts.next();
                session.setFindings("DRAFT-1", IntStream.range(0, count).mapToObj(_ -> finding("DRAFT-1", HIGH)).toList());
                session.clearChangedTestCaseIds();
                return null;
            }).when(reviewer).reviewChanged(session);
            fixingByReplacement();
            var tools = tools();
            var reasons = new ArrayList<Optional<DesignStopReason>>();

            for (int review = 0; review < counts.size(); review++) {
                tools.reviewTestCases();
                reasons.add(session.stopReason());
                if (session.stopReason().isEmpty()) {
                    tools.fixTestCases();
                }
            }

            assertThat(reasons.subList(0, counts.size() - 1)).allMatch(Optional::isEmpty);
            assertThat(reasons.getLast()).hasValue(finalReason);
            assertThat(session.previousBlockingCounts()).hasValueSatisfying(previous -> assertThat(previous.getOrDefault(HIGH, 0L))
                    .isEqualTo(counts.getLast().longValue()));
        }

        @Test
        void reviewTestCases_shouldRestoreTheDeletedTestCasesThatOpenGapsName_andDropThoseGaps_whenTheLoopStops() {
            generated();
            session.addDraft(testCase("Old"));
            var deletion = finding("DRAFT-2", HIGH, UNNEEDED_TEST_CASE, List.of(), DELETE_TEST_CASE);
            var ownFinding = finding("DRAFT-2", LOW);
            session.setFindings("DRAFT-2", List.of(ownFinding));
            session.delete("DRAFT-2", deletion, DELETED);
            var gap = finding(null, HIGH, COVERAGE_GAP, List.of("DRAFT-2"), ADD_TEST_CASE);
            var otherGap = finding(null, HIGH, COVERAGE_GAP, List.of(), ADD_TEST_CASE);
            when(config.getMaxIterations()).thenReturn(1);
            reviewing(List.of());
            doAnswer(_ -> {
                session.setSuiteFindings(List.of(gap, otherGap));
                return null;
            }).when(reviewer).reviewSet(session);

            var result = tools().reviewTestCases();

            assertThat(result).isEqualTo("Finished (iteration_limit); publish next.");
            assertThat(session.testCases()).containsEntry("DRAFT-2", testCase("Old"));
            assertThat(session.findings().get("DRAFT-2")).as("the findings of its last review, its deletion included")
                    .containsExactly(ownFinding, deletion);
            assertThat(session.deletedTestCases()).isEmpty();
            assertThat(session.suiteFindings()).containsExactly(otherGap);
            assertThat(session.changes()).extracting(TestCaseChange::change).containsExactly(DELETED, RESTORED);
        }

        static Stream<Arguments> outOfOrderReviews() {
            return Stream.of(
                    Arguments.of((Consumer<DesignSession>) _ -> {
                    }, "There are no test cases to review; generate them first."),
                    Arguments.of((Consumer<DesignSession>) session -> {
                        session.addDraft(testCase("First"));
                        session.setStopReason(DesignStopReason.CONVERGED);
                    }, "The design is finished; publish the test cases next."),
                    Arguments.of((Consumer<DesignSession>) session -> {
                        session.addDraft(testCase("First"));
                        session.setIteration(1);
                    }, "The test cases are already reviewed; fix them next."));
        }

        @ParameterizedTest
        @MethodSource("outOfOrderReviews")
        void reviewTestCases_shouldBeSentBack_outOfOrder(Consumer<DesignSession> preparation, String message) {
            preparation.accept(session);

            assertSentBack(tools()::reviewTestCases, message);

            verifyNoInteractions(reviewer);
        }

        @Test
        void reviewTestCases_shouldEndTheRun_whenTheReviewFails() {
            generated();
            doThrow(new IllegalStateException("review model unavailable")).when(reviewer).reviewChanged(session);

            assertEndsTheRun(tools()::reviewTestCases, "review model unavailable");
            assertThat(session.iteration()).isZero();
        }
    }

    @Nested
    class Fix {
        static Stream<Arguments> outOfOrderFixes() {
            return Stream.of(
                    Arguments.of(0, 0, null, "There is no review to fix yet; review the test cases first."),
                    Arguments.of(1, 1, null, "The test cases are already fixed; review them next."),
                    Arguments.of(1, 0, DesignStopReason.CONVERGED, "The design is finished; publish the test cases next."));
        }

        @ParameterizedTest
        @MethodSource("outOfOrderFixes")
        void fixTestCases_shouldBeSentBack_outsideTheFixLoop(int iteration, int fixes, DesignStopReason stopReason, String message) {
            generated();
            session.setIteration(iteration);
            for (int fix = 0; fix < fixes; fix++) {
                session.countFix();
            }
            if (stopReason != null) {
                session.setStopReason(stopReason);
            }

            assertSentBack(tools()::fixTestCases, message);

            verifyNoInteractions(generator);
        }

        @Test
        void fixTestCases_shouldEndTheRun_whenTheFixFails_withoutCountingIt() {
            generated();
            session.setIteration(1);
            when(generator.fix(session)).thenThrow(new IllegalStateException("fixer unavailable"));

            assertEndsTheRun(tools()::fixTestCases, "fixer unavailable");
            assertThat(session.fixes()).isZero();
        }
    }

    @Nested
    class Publish {
        private static final String REPORT = "Publishing the test cases of PROJ-1 failed: ";

        @BeforeEach
        void stopTheLoop() {
            generated();
            session.addDraft(testCase("Second"));
            session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of()));
            session.setDuplicateCheck("DRAFT-2", new DuplicateCheck(List.of()));
            session.setStoryId(10);
            session.setIteration(1);
            session.setStopReason(DesignStopReason.CONVERGED);
            recordWrites();
        }

        @Test
        void publishTestCases_shouldSaveClassifyThenCommentAndSetTheStatusOfEachTestCase() {
            var result = tools().publishTestCases();

            assertThat(result).isEqualTo("Published 2 test case(s).");
            assertThat(calls).containsExactly("save First", "link PROJ-T1", "save Second", "link PROJ-T2",
                    "classify [PROJ-T1, PROJ-T2]", "comment PROJ-T1", "status PROJ-T1", "comment PROJ-T2", "status PROJ-T2");
            assertThat(session.duplicateChecks()).containsOnlyKeys("PROJ-T1", "PROJ-T2");
            assertThat(session.isClassified()).isTrue();
            assertThat(session.isPublished()).isTrue();
            assertThat(session.publishingAttempts()).isEqualTo(1);
            var classified = ((TextContent) classification.lastMessage().getFirst()).text();
            assertThat(classified).startsWith("## Test cases\n[{").endsWith("}]")
                    .contains("\"key\":\"PROJ-T1\"", "\"name\":\"Second\"", "\"acceptanceCriteriaIds\":[");
        }

        @Test
        void publishTestCases_shouldPublishNothingAndClassifyNothing_whenEveryTestCaseWasDeleted() {
            for (var testCaseId : List.copyOf(session.testCases().keySet())) {
                session.delete(testCaseId, finding(testCaseId, CRITICAL, DUPLICATE_COVERAGE, List.of(), DELETE_TEST_CASE), DELETED);
            }

            assertThat(tools().publishTestCases()).isEqualTo("Published 0 test case(s).");

            assertThat(calls).isEmpty();
            assertThat(session.isPublished()).isTrue();
        }

        @Test
        void publishTestCases_shouldUpdateTheExistingTestCaseThatFullyCoversADeletedOne_whenEveryTestCaseWasDeleted() {
            session.setDuplicateCheck("DRAFT-1", new DuplicateCheck(List.of(new OverlappingTestCase("PROJ-T9", "Same login", true))));
            session.delete("DRAFT-1", finding("DRAFT-1", CRITICAL, DUPLICATE_COVERAGE, List.of("PROJ-T9"), DELETE_TEST_CASE), DELETED);
            session.delete("DRAFT-2", finding("DRAFT-2", CRITICAL, DUPLICATE_COVERAGE, List.of(), DELETE_TEST_CASE), DELETED);
            when(client.fetchLinkedIssueIds("PROJ-T9")).thenReturn(List.of());

            assertThat(tools().publishTestCases()).isEqualTo("Published 0 test case(s).");

            assertThat(calls).containsExactly("link PROJ-T9", "comment PROJ-T9");
            assertThat(classifiedKeys).isEmpty();
        }

        @Test
        void publishTestCases_shouldResumeAfterTheLastCompletedWrite_whenAStatusChangeGotNoAnswer() {
            doThrow(unreachable()).when(client).changeStatus("PROJ", "PROJ-T1", "Review Complete");
            var tools = tools();

            assertSentBack(tools::publishTestCases, REPORT + "setting the status of the test case PROJ-T1 failed: Zephyr API could not be "
                    + "reached. Publishing attempts: 1. Test cases saved so far: PROJ-T1 (incomplete), PROJ-T2 (incomplete). Publish the "
                    + "test cases again to resume.");
            assertThat(session.isPublished()).isFalse();
            calls.clear();
            doAnswer(invocation -> calls.add("status %s".formatted(invocation.getArgument(1, String.class)))).when(client)
                    .changeStatus(anyString(), anyString(), anyString());
            tools.publishTestCases();

            assertThat(calls).containsExactly("status PROJ-T1", "comment PROJ-T2", "status PROJ-T2");
            assertThat(session.isPublished()).isTrue();
            assertThat(session.publishingAttempts()).isEqualTo(2);
        }

        @Test
        void publishTestCases_shouldNotSaveATestCaseTwice_whenASaveGotNoAnswer() {
            var outcomes = new ArrayList<Object>(List.of("PROJ-T1", unreachable(), "PROJ-T2"));
            doAnswer(invocation -> {
                calls.add("save %s".formatted(invocation.getArgument(0, NewTestCase.class).name()));
                var outcome = outcomes.removeFirst();
                if (outcome instanceof RuntimeException failure) {
                    throw failure;
                }
                return Optional.of(outcome);
            }).when(client).createTestCase(any(), anyString());
            var tools = tools();

            assertSentBack(tools::publishTestCases, REPORT + "saving the test case Second failed");
            tools.publishTestCases();

            assertThat(calls).filteredOn(call -> call.startsWith("save")).containsExactly("save First", "save Second", "save Second");
            assertThat(session.testCases().sequencedKeySet()).containsExactly("PROJ-T1", "PROJ-T2");
            assertThat(session.isPublished()).isTrue();
        }

        @Test
        void publishTestCases_shouldEndTheRunWithTheReport_whenTheFourthAttemptFailsToo() {
            doThrow(unreachable()).when(client).linkStory("PROJ-T1", 10);
            var tools = tools();

            for (int attempt = 1; attempt < DesignTools.MAX_PUBLISHING_ATTEMPTS; attempt++) {
                assertSentBack(tools::publishTestCases, "Publishing attempts: %d.".formatted(attempt));
            }

            assertEndsTheRun(tools::publishTestCases, REPORT + "linking the test case PROJ-T1 to the story failed: Zephyr API could not "
                    + "be reached. Publishing attempts: 4. Test cases saved so far: PROJ-T1 (incomplete).");
            assertThat(session.endingFailure()).hasValueSatisfying(failure -> assertThat(failure).hasRootCauseInstanceOf(
                    HttpCallException.class));
            assertThat(calls).filteredOn(call -> call.startsWith("save")).containsExactly("save First");
            assertThat(session.isPublished()).isFalse();
        }

        @Test
        void publishTestCases_shouldEndTheRunAtOnceWithTheReport_whenAnotherAttemptCannotFixTheFailure() {
            doThrow(new IllegalStateException("The test case PROJ-T1 has no 'Review Comments' field")).when(client)
                    .addReviewComment(anyString(), anyString());

            assertEndsTheRun(tools()::publishTestCases, REPORT + "commenting the test case PROJ-T1 failed: The test case PROJ-T1 has no "
                    + "'Review Comments' field. Publishing attempts: 1. Test cases saved so far: PROJ-T1 (incomplete), PROJ-T2 "
                    + "(incomplete).");
            verify(client, never()).changeStatus(anyString(), anyString(), anyString());
        }

        @Test
        void publishTestCases_shouldEndTheRun_whenTheClassificationFails_withoutWritingTheReviews() {
            classification.respondingWith(_ -> new IllegalStateException("provider down"));

            assertEndsTheRun(tools()::publishTestCases, "provider down");

            verify(client, never()).addReviewComment(anyString(), anyString());
            assertThat(session.isClassified()).isFalse();
        }

        @ParameterizedTest
        @MethodSource("classificationsWithoutAResult")
        void publishTestCases_shouldPublishTheReviewsOnce_whenTheClassificationEndsWithoutClassifiedTestCases(Object outcome) {
            classification.respondingWith(_ -> outcome);
            var result = new ArrayList<String>();

            var logged = loggedMessagesOf(DesignTools.class, () -> result.add(tools().publishTestCases()));

            assertThat(result).containsExactly("Published 2 test case(s).");
            assertThat(calls).containsExactly("save First", "link PROJ-T1", "save Second", "link PROJ-T2",
                    "classify [PROJ-T1, PROJ-T2]", "comment PROJ-T1", "status PROJ-T1", "comment PROJ-T2", "status PROJ-T2");
            assertThat(logged).contains(
                    "The classification ended without classified test cases. The test cases of PROJ-1 are published without it.");
            assertThat(session.isClassified()).isTrue();
            assertThat(session.isPublished()).isTrue();
        }

        static Stream<Arguments> classificationsWithoutAResult() {
            return Stream.of(Arguments.of(new OutputGuardrailException("The guardrails have reached the maximum number of retries")),
                    Arguments.of(new ToolExecutionException("""
                            Retry policy exceeded because of max retries. Original error: The arguments of this tool call could not be \
                            parsed""", TIMEOUT)),
                    Arguments.of((Object) null));
        }

        @Test
        void publishTestCases_shouldEndTheRun_whenALabelWriteOfTheClassificationFailsForAReasonAnotherAttemptCannotFix() {
            classification.respondingWith(_ -> {
                session.recordLabellingFailure(new PublishFailure(Write.LABELLING, "PROJ-T1", new IllegalStateException("Zephyr is down")));
                return new ToolExecutionException("Error while adding the labels [ui] to the test case PROJ-T1: Zephyr is down",
                        NON_RETRYABLE_ERROR);
            });

            assertEndsTheRun(tools()::publishTestCases, REPORT + "labelling the test case PROJ-T1 failed: Zephyr is down.");

            verify(client, never()).addReviewComment(anyString(), anyString());
            assertThat(session.isClassified()).isFalse();
        }

        @Test
        void publishTestCases_shouldClassifyOnlyTheUnlabelledTestCasesAgain_whenALabelWriteGotNoAnswer() {
            var answers = new ArrayList<Object>(List.of(new ClassifiedTestCases(null, List.of())));
            classification.respondingWith(_ -> {
                if (session.publishingAttempts() > 1) {
                    return answers.removeFirst();
                }
                session.markDone("PROJ-T1", Completion.LABELS);
                session.recordLabellingFailure(new PublishFailure(Write.LABELLING, "PROJ-T2", unreachable()));
                return new ToolExecutionException("Error while adding the labels [ui] to the test case PROJ-T2", NON_RETRYABLE_ERROR);
            });
            var tools = tools();

            assertSentBack(tools::publishTestCases, REPORT + "labelling the test case PROJ-T2 failed");
            tools.publishTestCases();

            assertThat(classifiedKeys).containsExactly(List.of("PROJ-T1", "PROJ-T2"), List.of("PROJ-T2"));
            assertThat(session.isPublished()).isTrue();
        }

        @Test
        void publishTestCases_shouldEndTheRun_whenTheClassificationExhaustsTheBudget_withoutWritingTheReviews() {
            classification.respondingWith(_ -> new BudgetExceededException("Token budget exceeded"));

            assertEndsTheRun(tools()::publishTestCases, "Token budget exceeded");

            verify(client, never()).addReviewComment(anyString(), anyString());
            verify(client, never()).changeStatus(anyString(), anyString(), anyString());
            assertThat(session.isClassified()).isFalse();
        }

        @Test
        void publishTestCases_shouldNeitherSaveNorClassifyAgain_whenRepeatedAfterTheClassification() {
            session.countPublishingAttempt();
            new DesignPublisher(() -> client).save(session);
            session.markClassified();
            calls.clear();

            tools().publishTestCases();

            assertThat(calls).containsExactly("comment PROJ-T1", "status PROJ-T1", "comment PROJ-T2", "status PROJ-T2");
        }

        @Test
        void publishTestCases_shouldBeSentBack_afterItPublished_withoutWriting() {
            session.markPublished();

            assertSentBack(tools()::publishTestCases, "The test cases are already published; return the final result next.");

            verifyNoInteractions(reviewer, client);
            assertThat(session.publishingAttempts()).isZero();
        }

        @Test
        void publishTestCases_shouldBeSentBack_beforeTheLoopStopped_withoutWriting() {
            session = new DesignSession(STORY_KEY);
            generated();

            assertSentBack(tools()::publishTestCases, "The review loop is not finished yet");

            verifyNoInteractions(reviewer, client);
        }

        private void recordWrites() {
            lenient().when(client.createTestCase(any(), anyString())).thenAnswer(invocation -> {
                var name = invocation.getArgument(0, NewTestCase.class).name();
                calls.add("save %s".formatted(name));
                return Optional.of(name.equals("First") ? "PROJ-T1" : "PROJ-T2");
            });
            lenient().doAnswer(invocation -> calls.add("link %s".formatted(invocation.getArgument(0, String.class)))).when(client)
                    .linkStory(anyString(), anyLong());
            lenient().when(client.reviewCommentParts(anyString()))
                    .thenAnswer(invocation -> List.of(invocation.getArgument(0, String.class)));
            lenient().doAnswer(invocation -> calls.add("comment %s".formatted(invocation.getArgument(0, String.class)))).when(client)
                    .addReviewComment(anyString(), anyString());
            lenient().doAnswer(invocation -> calls.add("status %s".formatted(invocation.getArgument(1, String.class)))).when(client)
                    .changeStatus(anyString(), anyString(), anyString());
        }

        // A Zephyr that was not reached, as HttpCalls reports it.
        private static HttpCallException unreachable() {
            var failure = mock(HttpCallException.class);
            lenient().when(failure.statusCode()).thenReturn(OptionalInt.empty());
            lenient().when(failure.getMessage()).thenReturn("Zephyr API could not be reached");
            lenient().when(failure.answer()).thenReturn(Optional.empty());
            return failure;
        }
    }

    private void reviewing(List<ReviewFinding> findings) {
        doAnswer(_ -> {
            for (var testCaseId : session.changedTestCaseIds()) {
                session.recordReview(testCaseId, findings.stream().filter(f -> testCaseId.equals(f.ownerTestCaseId())).toList());
            }
            session.clearChangedTestCaseIds();
            return null;
        }).when(reviewer).reviewChanged(session);
    }

    private void fixingByReplacement() {
        when(generator.fix(session)).thenAnswer(_ -> {
            session.replaceFixed("DRAFT-1", testCase("First"));
            return "fixed";
        });
    }

    private static RuntimeException duplicateCheckFailure() {
        return duplicateCheckException("The duplicate check of PROJ-1 failed");
    }

    @Nested
    class DesignResultToolTests {
        private final DesignSession session = new DesignSession("PROJ-1");
        private final DesignResultTool resultTool = new DesignResultTool(session);

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"  ", "The Jira story PROJ-1 does not exist."})
        void returnDesignResult_shouldBeSentBackWithTheStepsNotDone_untilTheLoopStoppedAndTheTestCasesArePublished(String comments) {
            session.addDraft(testCase("First"));

            assertThatThrownBy(() -> resultTool.returnDesignResult(comments))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("The design is not complete yet: finish the review loop; publish the test cases.");
            session.setStopReason(DesignStopReason.ITERATION_LIMIT);
            assertThatThrownBy(() -> resultTool.returnDesignResult(comments))
                    .hasMessage("The design is not complete yet: publish the test cases.");
        }

        @Test
        void returnDesignResult_shouldFillTheResultFromTheSession_whenTheDesignIsComplete() {
            session.addDraft(testCase("First"));
            session.setIteration(4);
            session.setStopReason(DesignStopReason.ITERATION_LIMIT);
            session.addDraft(testCase("Merged"));
            var merge = finding("DRAFT-2", CRITICAL, DUPLICATE_COVERAGE, List.of("DRAFT-1"), DELETE_TEST_CASE);
            session.delete("DRAFT-2", merge, MERGED);
            session.markPublished();

            var result = resultTool.returnDesignResult(null);

            assertThat(result).isEqualTo(new TestCaseDesignResult(null, List.of("DRAFT-1"), 4, DesignStopReason.ITERATION_LIMIT,
                    List.of(new TestCaseChange("Merged", MERGED, merge.description()))));
            assertThat(JsonMappers.toJson(result))
                    .isEqualTo("""
                            {"llmComments":null,"testCaseKeys":["DRAFT-1"],"iterations":4,"stopReason":"iteration_limit",\
                            "changes":[{"testCaseName":"Merged","change":"merged","finding":"duplicate coverage problem"}]}""");
        }

        @Test
        void returnDesignResult_shouldLetTheModelWriteOnlyItsComment_sinceTheSessionFillsTheRest() {
            var specification = toolSpecificationsFrom(DesignResultTool.class).getFirst();

            assertThat(specification.name()).isEqualTo("returnDesignResult");
            assertThat(specification.parameters().properties()).containsOnlyKeys("llmComments");
            assertThat(specification.parameters().required()).isEmpty();
        }

        @Test
        void returnDesignResult_shouldKeepTheModelsComment_whenTheDesignIsComplete() {
            session.setStopReason(DesignStopReason.CONVERGED);
            session.markPublished();

            assertThat(resultTool.returnDesignResult("All fine").llmComments()).isEqualTo("All fine");
        }
    }

    @Nested
    class ClassificationToolsTests {
        @Mock
        private ZephyrClient client;
        private final DesignSession labelled = new DesignSession(STORY_KEY);

        @Test
        void addLabels_shouldAddTheLabelsToTheTestCase_recordItsLabels_andConfirm() {
            var result = new ClassificationTools(client, List.of("TEST-1"), labelled).addLabels("TEST-1", List.of("L1", "L2"));

            verify(client).addLabels("TEST-1", List.of("L1", "L2"));
            assertThat(result).isEqualTo("Successfully added labels L1, L2 to the test case with key(ID) 'TEST-1'");
            assertThat(labelled.isDone("TEST-1", Completion.LABELS)).isTrue();
        }

        @Test
        void addLabels_shouldSendBackAKeyOutsideTheClassifiedTestCases_withoutLabelling() {
            var tools = new ClassificationTools(client, List.of("TEST-1", "TEST-2"), labelled);

            assertThatThrownBy(() -> tools.addLabels("OTHER-9", List.of("ui")))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessage("'OTHER-9' is not one of the test cases to classify: TEST-1, TEST-2.");
            verifyNoInteractions(client);
        }

        @Test
        void addLabels_shouldQuoteOnlyTheFirst50CharactersOfAnUnknownKey() {
            var quotedPart = "%s😀".formatted("X".repeat(49));
            var longKey = "%stail".formatted(quotedPart);

            assertThatThrownBy(() -> new ClassificationTools(client, List.of("TEST-1"), labelled).addLabels(longKey, List.of("ui")))
                    .hasMessage("'%s' is not one of the test cases to classify: TEST-1.".formatted(quotedPart));
        }

        @Test
        void addLabels_shouldSendBackAMissingKeyOrMissingLabels() {
            var tools = new ClassificationTools(client, List.of("TEST-1"), labelled);

            assertThatThrownBy(() -> tools.addLabels(null, List.of("ui")))
                    .hasMessage("'' is not one of the test cases to classify: TEST-1.");
            assertThatThrownBy(() -> tools.addLabels("TEST-1", null)).isInstanceOf(ToolExecutionException.class)
                    .hasMessage("labels is required.");
            verifyNoInteractions(client);
        }

        @Test
        void addLabels_shouldEndTheRun_andRecordTheFailedLabelling_whenTheTestManagementSystemFails() {
            doThrow(new IllegalStateException("Zephyr is down")).when(client).addLabels("TEST-1", List.of("ui"));

            assertThatThrownBy(() -> new ClassificationTools(client, List.of("TEST-1"), labelled).addLabels("TEST-1", List.of("ui")))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("Zephyr is down");
            assertThat(labelled.takeLabellingFailure()).hasValueSatisfying(failure -> {
                assertThat(failure.write()).isEqualTo(Write.LABELLING);
                assertThat(failure).hasMessage("labelling the test case TEST-1 failed: Zephyr is down");
            });
            assertThat(labelled.isDone("TEST-1", Completion.LABELS)).isFalse();
        }
    }
}
