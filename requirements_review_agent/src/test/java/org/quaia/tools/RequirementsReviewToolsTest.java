// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.service.Result;
import org.junit.jupiter.api.AfterEach;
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
import org.slf4j.MDC;
import org.quaia.agents.FocusedReviewAgent;
import org.quaia.agents.FocusedReviewAgent.ReviewFinding;
import org.quaia.agents.FocusedReviewAgent.ReviewFindings;
import org.quaia.agents.RequirementsReviewAgent.RequirementsReviewFeedback;
import org.quaia.agents.ReviewMergeAgent;
import org.quaia.core.AgentConfig;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.jira.JiraRestClient.FieldText;
import org.quaia.core.clients.jira.JiraRestClient.IssueText;
import org.quaia.core.clients.vector.DocumentPage;
import org.quaia.core.clients.vector.DocumentRetrieval;
import org.quaia.core.clients.vector.DocumentRetrieval.RetrievalScope;
import org.quaia.core.manager.BudgetManager;
import org.quaia.tools.RequirementsReviewTools.AttachmentReviewTools;
import org.quaia.tools.RequirementsReviewTools.ReferenceDocumentationReviewTools;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.agents.FocusedReviewAgent.Severity.MAJOR;
import static org.quaia.agents.FocusedReviewAgent.Severity.MINOR;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.core.clients.jira.JiraRestClient.IssueKeySource.MODEL;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.ATTACHMENT;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.PAGE_BODY;
import static org.quaia.core.clients.vector.DocumentPage.DocumentSource.CONFLUENCE;

@ExtendWith(MockitoExtension.class)
class RequirementsReviewToolsTest {
    private static final String ISSUE_KEY = "PROJ-1";
    private static final String ISSUE_SUMMARY = "Login";
    private static final String ISSUE_DESCRIPTION = "As a user I want to log in";
    private static final String ISSUE_SECTION = "## Jira issue content\nLogin\n\nAs a user I want to log in";
    private static final List<String> ERROR_HANDLING = List.of("error handling");
    private static final int MAX_FOCUS_AREAS = 3;
    private static final String TASK_ID = "task-9";
    private static final String TITLE = "**Review Feedback from Testing Team**";
    private static final DocumentPage PAGE = new DocumentPage(new DocumentPage.Part(CONFLUENCE, "SPEC", "1", "Login spec", null, null,
            null, "http://wiki/1", null, null, null, PAGE_BODY, "Login spec", "Login spec", "Login locks after 3 failed attempts", null,
            null, 0, null), null);

    @Mock
    private JiraRestClient jira;
    @Mock
    private FocusedReviewAgent reviewer;
    @Mock
    private ReviewMergeAgent merger;
    @Mock
    private DocumentRetrieval documentRetrieval;

    private final BudgetManager budgetManager = new BudgetManager(new AgentConfig());
    private final List<List<Content>> reviewRequests = new CopyOnWriteArrayList<>();
    private final Map<String, String> taskOfFocusArea = new ConcurrentHashMap<>();
    private final Map<String, String> logTaskOfFocusArea = new ConcurrentHashMap<>();
    private final List<String> mergeInputs = new CopyOnWriteArrayList<>();
    private Function<String, OperationExecutionResult<ReviewFindings>> reviewOutcome = RequirementsReviewToolsTest::findingOn;
    private List<ReviewFinding> mergedFindings = List.of(finding(MAJOR, "merged finding"));

    @BeforeEach
    void setUp() {
        lenient().when(jira.issue(anyString())).thenReturn(new IssueText("10001", ISSUE_KEY, ISSUE_SUMMARY, ISSUE_DESCRIPTION));
        lenient().when(jira.attachments(anyString())).thenReturn(Collections.unmodifiableSequencedMap(new LinkedHashMap<>()));
        lenient().when(reviewer.review(anyList())).thenAnswer(invocation -> {
            List<Content> request = invocation.getArgument(0);
            reviewRequests.add(request);
            var focusArea = textOf(request.getFirst()).substring("## Review focus area\n".length());
            taskOfFocusArea.put(focusArea, budgetManager.activeTaskId());
            logTaskOfFocusArea.put(focusArea, String.valueOf(MDC.get("taskId")));
            return Result.builder().content(focusArea).build();
        });
        lenient().when(reviewer.executeAndGetResult(any())).thenAnswer(invocation -> {
            Supplier<Result<?>> run = invocation.getArgument(0);
            return reviewOutcome.apply((String) run.get().content());
        });
        lenient().when(merger.merge(anyList())).thenAnswer(invocation -> {
            List<Content> request = invocation.getArgument(0);
            mergeInputs.add(textOf(request.getFirst()));
            return Result.builder().content("merged").build();
        });
        lenient().when(merger.executeAndGetResult(any())).thenAnswer(invocation -> {
            Supplier<Result<?>> run = invocation.getArgument(0);
            run.get();
            return success(mergedFindings);
        });
        lenient().when(documentRetrieval.retrieve(anyList(), any())).thenReturn(List.of(PAGE));
    }

    @AfterEach
    void resetBudget() {
        budgetManager.reset();
        MDC.clear();
    }

    @ParameterizedTest
    @ValueSource(classes = {AttachmentReviewTools.class, ReferenceDocumentationReviewTools.class})
    void reviewIssue_shouldEndTheRunWithItsFeedback_whenItIsTheLastToolOfAResponse(Class<?> toolsType) {
        var reviewIssue = Arrays.stream(toolsType.getDeclaredMethods()).filter(method -> method.getName().equals("reviewIssue"))
                .findFirst().orElseThrow();

        assertThat(reviewIssue.getAnnotation(Tool.class).returnBehavior()).isEqualTo(IMMEDIATE_IF_LAST);
    }

    @Nested
    class AttachmentReview {
        private AttachmentReviewTools tools;

        @BeforeEach
        void createTools() {
            tools = new AttachmentReviewTools(MAX_FOCUS_AREAS, jira, reviewer, merger, budgetManager);
        }

        @Test
        void reviewIssue_shouldReviewTheIssueContentAndItsAttachments_withoutRetrieval() {
            var image = ImageContent.from("cG5n", "image/png");
            when(jira.attachments(ISSUE_KEY)).thenReturn(attachments(Map.of("mock.png", image)));

            var messages = loggedMessagesOf(RequirementsReviewTools.class,
                    () -> tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING));

            assertThat(reviewRequests).singleElement().satisfies(request -> {
                assertThat(request).hasSize(5);
                assertThat(textOf(request.get(0))).isEqualTo("## Review focus area\nerror handling");
                assertThat(textOf(request.get(1))).isEqualTo(ISSUE_SECTION);
                assertThat(textOf(request.get(2))).isEqualTo("=== Attachment 1 of 1: \"mock.png\" - start ===");
                assertThat(request.get(3)).isSameAs(image);
                assertThat(textOf(request.get(4))).isEqualTo("=== Attachment 1 of 1: \"mock.png\" - end ===");
            });
            assertThat(messages).contains("Reviewing issue PROJ-1 with 1 attachment(s)", "Posted the review comment on issue PROJ-1");
            verify(documentRetrieval, never()).retrieve(anyList(), any());
        }

        @Test
        void reviewIssue_shouldPostTheReviewWithItsTitleFocusAreaAndFinding_andReturnIt() {
            var feedback = tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING);

            var expected = """
                    **Review Feedback from Testing Team**

                    Reviewed focus areas: error handling

                    **Major** - Acceptance criteria
                    Problem: finding on error handling
                    Suggested change: State it.
                    Focus areas: error handling""";
            verify(jira).addComment(ISSUE_KEY, MODEL, expected);
            assertThat(feedback).isEqualTo(new RequirementsReviewFeedback(null, expected));
        }

        @ParameterizedTest
        @MethodSource("org.quaia.tools.RequirementsReviewToolsTest#focusAreasOutsideTheLimit")
        void reviewIssue_shouldSendTheModelBack_whenTheFocusAreaCountIsOutsideTheLimit(List<String> focusAreas, int count) {
            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, focusAreas))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(TRANSIENT_TOOL_ERROR))
                    .hasMessage("focusAreas must hold between 1 and 3 review focus areas; got %d.".formatted(count));

            verify(jira, never()).attachments(anyString());
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @ParameterizedTest
        @ValueSource(strings = {" ", "\t\n", " ", "\u001C", "　"})
        void reviewIssue_shouldSendTheModelBack_whenAFocusAreaIsBlank(String blank) {
            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, List.of("security", blank)))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessage("Every item of focusAreas must be a non-blank review focus area.");

            verify(reviewer, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldSendTheModelBack_whenAFocusAreaIsLongerThanTheLimit() {
            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, List.of("security", "F".repeat(401))))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessage("focusAreas[1] must be at most 400 characters long; got 401.");

            verify(jira, never()).attachments(anyString());
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"security", "SECURITY", " Security "})
        void reviewIssue_shouldSendTheModelBack_whenAFocusAreaRepeatsAnotherOne(String repeated) {
            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, List.of("security", "error handling", repeated)))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(TRANSIENT_TOOL_ERROR))
                    .hasMessage("Every item of focusAreas must be a different review focus area; '%s' repeats another one."
                            .formatted(repeated));

            verify(jira, never()).attachments(anyString());
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldCountTheLengthInCharactersAsTheModelWritesThem_notInUtf16Units() {
            var emojis = "😀".repeat(400);

            tools.reviewIssue(ISSUE_KEY, List.of(emojis));

            assertThat(reviewRequests).hasSize(1);
        }

        @Test
        void reviewIssue_shouldRunOneReviewPerFocusArea_onTheMaterialPreparedOnce_inTheTasksContext() {
            MDC.put("taskId", TASK_ID);
            var focusAreas = List.of("security", "F".repeat(400), "usability");

            budgetManager.callInTask(TASK_ID, () -> tools.reviewIssue(ISSUE_KEY, focusAreas));

            verify(jira).attachments(ISSUE_KEY);
            assertThat(reviewRequests).extracting(request -> textOf(request.getFirst()))
                    .containsExactlyInAnyOrder("## Review focus area\nsecurity", "## Review focus area\n" + "F".repeat(400),
                            "## Review focus area\nusability");
            assertThat(reviewRequests).allSatisfy(request -> assertThat(request.subList(1, request.size()))
                    .extracting(RequirementsReviewToolsTest::textOf).containsExactly(ISSUE_SECTION));
            assertThat(taskOfFocusArea).hasSize(3).allSatisfy((_, task) -> assertThat(task).isEqualTo(TASK_ID));
            assertThat(logTaskOfFocusArea).allSatisfy((_, task) -> assertThat(task).isEqualTo(TASK_ID));
        }

        @Test
        void reviewIssue_shouldMergeTheFindingsLabelledWithTheirFocusAreas_inTheOrderOfTheFocusAreas() {
            var messages = loggedMessagesOf(RequirementsReviewTools.class,
                    () -> assertThat(tools.reviewIssue(ISSUE_KEY, List.of("security", "usability")).suggestedImprovements())
                            .contains("Reviewed focus areas: security, usability", "Problem: merged finding"));

            assertThat(mergeInputs).singleElement().asString()
                    .startsWith("## Review focused on 'security'\n[{\"severity\":\"MAJOR\",\"storyPart\":\"Acceptance criteria\","
                            + "\"problem\":\"finding on security\",\"suggestedChange\":\"State it.\",\"referenceDocumentation\":[],"
                            + "\"focusAreas\":[\"security\"]}]")
                    .endsWith("## Review focused on 'usability'\n[{\"severity\":\"MAJOR\",\"storyPart\":\"Acceptance criteria\","
                            + "\"problem\":\"finding on usability\",\"suggestedChange\":\"State it.\",\"referenceDocumentation\":[],"
                            + "\"focusAreas\":[\"usability\"]}]");
            assertThat(messages).contains("2 of 2 focused review(s) of issue PROJ-1 succeeded",
                    "Merged 2 focused review(s) into 1 finding(s)");
        }

        @Test
        void reviewIssue_shouldShowAMergedFindingOnce_withEveryFocusAreaThatRaisedIt() {
            mergedFindings = List.of(new ReviewFinding(MAJOR, "Criterion 2", "Same gap", "Fix it.", null,
                    List.of("security", "usability")));

            var comment = tools.reviewIssue(ISSUE_KEY, List.of("security", "usability")).suggestedImprovements();

            assertThat(comment).containsOnlyOnce("Same gap").contains("Focus areas: security, usability");
        }

        @Test
        void reviewIssue_shouldPostTheUnmergedFindings_whenTheMergeReturnsNone() {
            mergedFindings = List.of();

            var messages = loggedMessagesOf(RequirementsReviewTools.class, () -> assertThat(tools.reviewIssue(ISSUE_KEY,
                    List.of("security", "usability")).suggestedImprovements()).contains("finding on security", "finding on usability")
                    .doesNotContain("No findings"));

            assertThat(messages).contains("The merge of 2 focused review(s) of issue PROJ-1 returned no finding; posting the unmerged "
                    + "findings");
        }

        @Test
        void reviewIssue_shouldKeepOnlyTheReviewedFocusAreasTheMergeNames_andLogAFindingWithoutAny() {
            mergedFindings = List.of(new ReviewFinding(MAJOR, "Criterion 1", "Kept gap", "Fix it.", null,
                    List.of("usability", "invented", "usability")), new ReviewFinding(MINOR, "Criterion 2", "Orphan gap", "Fix it.", null,
                    List.of("invented")));

            var messages = loggedMessagesOf(RequirementsReviewTools.class,
                    () -> assertThat(tools.reviewIssue(ISSUE_KEY, List.of("security", "usability")).suggestedImprovements())
                            .contains("Kept gap\nSuggested change: Fix it.\nFocus areas: usability\n\n")
                            .endsWith("Orphan gap\nSuggested change: Fix it.").doesNotContain("invented"));

            assertThat(messages).contains("The merge named no reviewed focus area for the finding on 'Criterion 2' of issue PROJ-1")
                    .containsOnlyOnce("Dropped the focus area 'invented', which no merged review covered, from the finding on "
                            + "'Criterion 1' of issue PROJ-1")
                    .contains("Dropped the focus area 'invented', which no merged review covered, from the finding on 'Criterion 2' of "
                            + "issue PROJ-1")
                    .noneMatch(message -> message.contains("'usability'"));
        }

        @Test
        void reviewIssue_shouldPutMajorFindingsFirst_keepingTheOrderOfTheModelWithinASeverity() {
            reviewOutcome = _ -> success(List.of(finding(MINOR, "minor one"), finding(MAJOR, "major one"), finding(MINOR, "minor two"),
                    finding(MAJOR, "major two")));

            var comment = tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING).suggestedImprovements();

            assertThat(comment).containsSubsequence("**Major**", "major one", "**Major**", "major two", "**Minor**", "minor one",
                    "**Minor**", "minor two");
            verify(merger, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldNotMerge_whenOnlyOneReviewHasFindings() {
            reviewOutcome = focusArea -> focusArea.equals("security") ? findingOn(focusArea) : success(List.of());

            var comment = tools.reviewIssue(ISSUE_KEY, List.of("security", "usability")).suggestedImprovements();

            assertThat(comment).contains("Reviewed focus areas: security, usability", "finding on security");
            verify(merger, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldPostTheNoFindingsLine_whenNoReviewFindsAnything() {
            reviewOutcome = _ -> success(List.of());

            tools.reviewIssue(ISSUE_KEY, List.of("security", "usability"));

            verify(jira).addComment(ISSUE_KEY, MODEL, """
                    **Review Feedback from Testing Team**

                    Reviewed focus areas: security, usability

                    No findings: the reviewed focus areas are clear, complete and testable.""");
            verify(merger, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldKeepEachFindingInOneBlock_andDropTheCitations_ofAReviewWithoutDocumentation() {
            reviewOutcome = _ -> success(List.of(new ReviewFinding(MINOR, " Criterion 1 ", "First line\n\n \nsecond line", "Fix\r\n\r\nit",
                    List.of(DocumentRetrieval.label(PAGE.part())), null)));

            var comment = tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING).suggestedImprovements();

            assertThat(comment).endsWith("""
                    **Minor** - Criterion 1
                    Problem: First line
                    second line
                    Suggested change: Fix
                    it
                    Focus areas: error handling""");
        }

        @Test
        void reviewIssue_shouldPostOnlyTheModelsFindings_whenTheIssueTextDoesNotMentionAnAttachment() {
            when(jira.attachments(ISSUE_KEY)).thenReturn(attachments(Map.of("flow.pdf", TextContent.from("flow"))));
            reviewOutcome = _ -> success(List.of(finding(MINOR, "minor one")));

            var comment = tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING).suggestedImprovements();

            assertThat(comment).endsWith("Problem: minor one\nSuggested change: State it.\nFocus areas: error handling")
                    .doesNotContain("flow.pdf", "**Major**");
        }

        @Test
        void reviewIssue_shouldReviewTheAdditionalFieldsWithTheSummaryAndDescription() {
            when(jira.issue(ISSUE_KEY)).thenReturn(new IssueText("10001", ISSUE_KEY, "Login", "h2. Story\nAs a user",
                    List.of(new FieldText("Business rules", "Locks after 3 attempts"))));

            tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING);

            assertThat(textOf(reviewRequests.getFirst().get(1)))
                    .isEqualTo("## Jira issue content\nLogin\n\nh2. Story\nAs a user\n\nBusiness rules:\nLocks after 3 attempts");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", " \n\t"})
        void reviewIssue_shouldNotReview_andAskForTheRequirements_whenTheDescriptionIsBlank(String description) {
            when(jira.issue(ISSUE_KEY)).thenReturn(new IssueText("10001", ISSUE_KEY, ISSUE_SUMMARY, description,
                    List.of(new FieldText("Business rules", "Locks after 3 attempts"))));

            var messages = loggedMessagesOf(RequirementsReviewTools.class, () -> assertThat(tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING))
                    .isEqualTo(new RequirementsReviewFeedback(null, """
                            **Review Feedback from Testing Team**

                            The story has no description, so it was not reviewed. Add its requirements and submit it again.""")));

            verify(jira).addComment(eq(ISSUE_KEY), eq(MODEL), anyString());
            verify(jira, never()).attachments(anyString());
            verify(reviewer, never()).executeAndGetResult(any());
            assertThat(messages).contains("Issue PROJ-1 has no description, so it is not reviewed");
        }

        @Test
        void reviewIssue_shouldEndTheRun_whenJiraRejectsTheComment() {
            doThrow(new IllegalStateException("Jira API answered with status 403")).when(jira).addComment(eq(ISSUE_KEY), eq(MODEL),
                    anyString());

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("adding the review comment to issue PROJ-1");
        }

        @Test
        void reviewIssue_shouldSkipAFailedReview_logIt_andNameItsFocusAreaInANote() {
            reviewOutcome = focusArea -> focusArea.equals("usability") ? failure("Token budget exceeded") : findingOn(focusArea);

            var messages = loggedMessagesOf(RequirementsReviewTools.class,
                    () -> assertThat(tools.reviewIssue(ISSUE_KEY, List.of("security", "usability", "performance")).suggestedImprovements())
                            .contains("Reviewed focus areas: security, performance")
                            .endsWith("\n\nNote: the following focus areas were not reviewed because of an error: usability."));

            assertThat(messages).contains("Review of focus area 'usability' for issue PROJ-1 failed; continuing without it.",
                    "2 of 3 focused review(s) of issue PROJ-1 succeeded");
            assertThat(mergeInputs).singleElement().asString().contains("'security'", "'performance'").doesNotContain("usability");
        }

        @Test
        void reviewIssue_shouldPostTheOnlySurvivingReviewWithTheNote_whenTheOtherWasInterrupted() {
            reviewOutcome = focusArea -> {
                if (focusArea.equals("a")) {
                    throw new AgentInterruptedException("the issue has no requirements");
                }
                return findingOn(focusArea);
            };

            assertThat(tools.reviewIssue(ISSUE_KEY, List.of("a", "b")).suggestedImprovements()).contains("Reviewed focus areas: b",
                    "Problem: finding on b").endsWith("Note: the following focus areas were not reviewed because of an error: a.");
            verify(merger, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldEndTheRunWithTheFirstFailure_withoutAComment_whenEveryReviewFailed() {
            reviewOutcome = focusArea -> failure(focusArea.equals("a") ? "provider down" : "too slow");

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, List.of("a", "b")))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("reviewing issue PROJ-1")
                    .hasMessageContaining("provider down");
            verify(merger, never()).executeAndGetResult(any());
            verify(jira, never()).addComment(anyString(), any(), anyString());
        }

        @Test
        void reviewIssue_shouldSkipTheFocusArea_whenThePromptGuardRejectsItsReview() {
            reviewOutcome = focusArea -> {
                if (focusArea.equals("b")) {
                    throw new PromptGuardException("injection detected");
                }
                return findingOn(focusArea);
            };

            var messages = loggedMessagesOf(RequirementsReviewTools.class,
                    () -> assertThat(tools.reviewIssue(ISSUE_KEY, List.of("a", "b", "c")).suggestedImprovements())
                            .endsWith("Note: the following focus areas were not reviewed because of an error: b."));

            assertThat(messages).contains("Review of focus area 'b' for issue PROJ-1 failed; continuing without it.",
                    "2 of 3 focused review(s) of issue PROJ-1 succeeded");
            assertThat(mergeInputs).singleElement().asString().contains("'a'", "'c'").doesNotContain("'b'");
        }

        @Test
        void reviewIssue_shouldEndTheTaskWithTheGuardRejection_whenEveryReviewWasRejected() {
            var firstRejection = new PromptGuardException("injection detected in a");
            reviewOutcome = focusArea -> {
                throw focusArea.equals("a") ? firstRejection : new PromptGuardException("injection detected in b");
            };

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, List.of("a", "b"))).isSameAs(firstRejection);
            verify(merger, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldEndTheRun_whenAReviewEndsWithoutFindings() {
            reviewOutcome = _ -> new OperationExecutionResult<>(SUCCESS, "Execution successful", null);

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("The sub-agent ended without findings.");
        }

        @Test
        void reviewIssue_shouldEndTheRun_whenTheMergeFails() {
            doReturn(new OperationExecutionResult<>(ERROR, "provider down")).when(merger).executeAndGetResult(any());

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, List.of("a", "b")))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("merging the focused reviews of issue PROJ-1")
                    .hasMessageContaining("provider down");
        }

        @Test
        void reviewIssue_shouldEndTheRun_whenTheMergeIsInterrupted() {
            doThrow(new AgentInterruptedException("nothing to merge")).when(merger).executeAndGetResult(any());

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, List.of("a", "b")))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("nothing to merge");
        }

        @Test
        void reviewIssue_shouldSendTheModelBack_whenTheIssueKeyIsWrong() {
            var wrongKey = new ToolExecutionException("'proj 1' is not a Jira issue key.", TRANSIENT_TOOL_ERROR);
            when(jira.issue("proj 1")).thenThrow(wrongKey);

            assertThatThrownBy(() -> tools.reviewIssue("proj 1", ERROR_HANDLING)).isSameAs(wrongKey);
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldEndTheRun_whenTheIssueCannotBeRead() {
            when(jira.issue(ISSUE_KEY)).thenThrow(new IllegalStateException("Jira API answered with status 500"));

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("reading issue PROJ-1");
            verify(jira, never()).attachments(anyString());
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldEndTheRun_whenTheAttachmentsCannotBeDownloaded() {
            when(jira.attachments(ISSUE_KEY)).thenThrow(new IllegalStateException("Jira API answered with status 500"));

            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, ERROR_HANDLING))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("downloading the attachments of issue PROJ-1");
            verify(reviewer, never()).executeAndGetResult(any());
        }
    }

    @Nested
    class ReferenceDocumentationReview {
        private ReferenceDocumentationReviewTools tools;

        @BeforeEach
        void createTools() {
            tools = new ReferenceDocumentationReviewTools(MAX_FOCUS_AREAS, jira, reviewer, merger, budgetManager, () -> documentRetrieval);
        }

        @ParameterizedTest
        @MethodSource("org.quaia.tools.RequirementsReviewToolsTest#invalidRetrievalQueries")
        void reviewIssue_shouldSendTheModelBack_whenTheRetrievalQueriesAreInvalid(List<String> queries, String message) {
            assertThatThrownBy(() -> review(queries, Map.of()))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(TRANSIENT_TOOL_ERROR))
                    .hasMessage(message);

            verify(documentRetrieval, never()).retrieve(anyList(), any());
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldPassEveryQueryAtTheLimitsToTheRetrieval() {
            var queries = List.of("login flow", "password reset", "AUTH-17", "session timeout", "Q".repeat(300));

            review(queries, Map.of());

            verify(documentRetrieval).retrieve(queries, RetrievalScope.UNSCOPED);
        }

        @Test
        void reviewIssue_shouldAppendTheDocumentationAfterTheIssueAndItsAttachments_andPostTheReview() {
            var image = ImageContent.from("cG5n", "image/png");
            when(jira.attachments(ISSUE_KEY)).thenReturn(attachments(Map.of("mock.png", image)));

            var messages = loggedMessagesOf(RequirementsReviewTools.class, () -> review(List.of("login flow"), Map.of()));

            var request = reviewRequests.getFirst();
            assertThat(request).hasSize(7);
            assertThat(textOf(request.get(1))).isEqualTo(ISSUE_SECTION);
            assertThat(textOf(request.get(2))).isEqualTo("=== Attachment 1 of 1: \"mock.png\" - start ===");
            assertThat(request.get(3)).isSameAs(image);
            assertThat(textOf(request.get(4))).isEqualTo("=== Attachment 1 of 1: \"mock.png\" - end ===");
            assertThat(request.subList(5, 7)).isEqualTo(DocumentRetrieval.assemble(List.of(PAGE)).contents());
            assertThat(messages).contains("Retrieved 1 reference documentation page(s) and passage(s) for issue PROJ-1",
                    "Posted the review comment on issue PROJ-1");
        }

        @Test
        void reviewIssue_shouldRetrieveNothing_whenTheDescriptionIsBlank() {
            when(jira.issue(ISSUE_KEY)).thenReturn(new IssueText("10001", ISSUE_KEY, ISSUE_SUMMARY, ""));

            assertThat(review(List.of("login flow"), Map.of()).suggestedImprovements()).startsWith(TITLE)
                    .endsWith("The story has no description, so it was not reviewed. Add its requirements and submit it again.");

            verify(documentRetrieval, never()).retrieve(anyList(), any());
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"spaceKey", "pageId", "documentName", "driveId", "folderPath"})
        void reviewIssue_shouldSendTheModelBack_whenAScopeValueIsLongerThanTheLimit(String parameter) {
            assertThatThrownBy(() -> review(List.of("q"), Map.of(parameter, "X".repeat(401))))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessage("%s must be at most 400 characters long; got 401.".formatted(parameter));

            verify(jira, never()).attachments(anyString());
            verify(documentRetrieval, never()).retrieve(anyList(), any());
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldPassTheScopeValuesAtTheLimitUnchanged() {
            review(List.of("q"), Map.of("spaceKey", "S".repeat(400), "folderPath", "F".repeat(400)));

            verify(documentRetrieval).retrieve(List.of("q"), new RetrievalScope("S".repeat(400), null, null, null, "F".repeat(400)));
        }

        @Test
        void reviewIssue_shouldValidateTheFocusAreas_afterTheQueries() {
            var focusAreas = List.of("security", " ");
            var queries = List.of("login flow");
            assertThatThrownBy(() -> tools.reviewIssue(ISSUE_KEY, focusAreas, queries, null, null, null, null, null))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessageContaining("non-blank review focus area");

            verify(documentRetrieval, never()).retrieve(anyList(), any());
        }

        @Test
        void reviewIssue_shouldEndTheRunWithoutAnyReview_whenTheRetrievalFails() {
            when(documentRetrieval.retrieve(anyList(), any())).thenThrow(new IllegalStateException("Document retrieval failed for: "
                    + "SharePoint.", new IllegalStateException("embedding service unreachable")));

            assertThatThrownBy(() -> review(List.of("login flow"), Map.of()))
                    .isInstanceOfSatisfying(ToolExecutionException.class, inCategory(NON_RETRYABLE_ERROR))
                    .hasMessageContaining("Document retrieval failed for: SharePoint.");
            verify(reviewer, never()).executeAndGetResult(any());
        }

        @Test
        void reviewIssue_shouldPassTheDocumentNameAsTheNameScope() {
            review(List.of("q"), Map.of("documentName", "Payments Spec (v2)"));

            verify(documentRetrieval).retrieve(List.of("q"), new RetrievalScope(null, null, "Payments Spec (v2)", null, null));
        }

        @Test
        void reviewIssue_shouldShowTheCitationsOfUsedParts_andDropTheOthers() {
            var usedPart = DocumentRetrieval.label(PAGE.part());
            reviewOutcome = _ -> success(List.of(new ReviewFinding(MAJOR, "Criterion 1", "Contradicts the spec", "Align it.",
                    List.of(usedPart, "Retention policy, passage 1 (source: Confluence; space: SPEC)", " " + usedPart), null)));

            var messages = loggedMessagesOf(RequirementsReviewTools.class, () -> assertThat(review(List.of("login flow"), Map.of())
                    .suggestedImprovements()).endsWith("Focus areas: error handling\nReference documentation: " + usedPart)
                    .doesNotContain("Retention policy"));

            assertThat(messages).contains("Dropped 1 citation(s) of documentation parts the review did not use from the finding on "
                    + "'Criterion 1' of issue PROJ-1");
        }

        @Test
        void reviewIssue_shouldShowOneLinePerCitedPart_inTheCitedOrder() {
            var filePage = new DocumentPage(new DocumentPage.Part(CONFLUENCE, "SPEC", "1", "Login spec", null, null, null,
                    "http://wiki/1", "att-1", "lockout.pdf", "application/pdf", ATTACHMENT, "lockout.pdf", "lockout.pdf > page 2",
                    "Locked for 15 minutes", 2, 3, 0, null), null);
            when(documentRetrieval.retrieve(anyList(), any())).thenReturn(List.of(PAGE, filePage));
            var passage = DocumentRetrieval.label(PAGE.part());
            var page = DocumentRetrieval.label(filePage.part());
            reviewOutcome = _ -> success(List.of(new ReviewFinding(MAJOR, "Criterion 1", "Contradicts the spec", "Align it.",
                    List.of(page, passage), null)));

            assertThat(review(List.of("login flow"), Map.of()).suggestedImprovements())
                    .endsWith("Focus areas: error handling\nReference documentation: %s\nReference documentation: %s"
                            .formatted(page, passage));
        }

        @Test
        void reviewIssue_shouldKeepACitation_thatRepeatsTheHeaderPrefix_andLogTheStrippedPrefix() {
            var usedPart = DocumentRetrieval.label(PAGE.part());
            reviewOutcome = _ -> success(List.of(new ReviewFinding(MAJOR, "Criterion 1", "Contradicts the spec", "Align it.",
                    List.of("Reference documentation: " + usedPart), null)));

            var messages = loggedMessagesOf(RequirementsReviewTools.class, () -> assertThat(review(List.of("login flow"), Map.of())
                    .suggestedImprovements()).endsWith("\nReference documentation: " + usedPart));

            assertThat(messages).contains("Stripped the prefix 'Reference documentation:' from a citation of the finding on 'Criterion 1' "
                    + "of issue PROJ-1");
        }

        @Test
        void reviewIssue_shouldGiveEveryFocusedReviewTheSameDocumentation_retrievedOnce() {
            review(List.of("login flow"), Map.of(), List.of("security", "usability"));

            verify(jira).attachments(ISSUE_KEY);
            verify(documentRetrieval).retrieve(List.of("login flow"), RetrievalScope.UNSCOPED);
            assertThat(reviewRequests).hasSize(2).allSatisfy(request -> assertThat(request).hasSize(4));
        }

        private RequirementsReviewFeedback review(List<String> queries, Map<String, String> scope) {
            return review(queries, scope, ERROR_HANDLING);
        }

        private RequirementsReviewFeedback review(List<String> queries, Map<String, String> scope, List<String> focusAreas) {
            return tools.reviewIssue(ISSUE_KEY, focusAreas, queries, scope.get("spaceKey"), scope.get("pageId"),
                    scope.get("documentName"), scope.get("driveId"), scope.get("folderPath"));
        }
    }

    static Stream<Arguments> focusAreasOutsideTheLimit() {
        return Stream.of(Arguments.of(List.of(), 0), Arguments.of(List.of("a", "b", "c", "d"), 4), Arguments.of(null, 0));
    }

    static Stream<Arguments> invalidRetrievalQueries() {
        var nullQuery = new ArrayList<String>();
        nullQuery.add(null);
        return Stream.of(
                Arguments.of(List.of(), "retrievalQueries must hold between 1 and 5 documentation search queries; got 0."),
                Arguments.of(Collections.nCopies(6, "q"),
                        "retrievalQueries must hold between 1 and 5 documentation search queries; got 6."),
                Arguments.of(null, "retrievalQueries must hold between 1 and 5 documentation search queries; got 0."),
                Arguments.of(List.of("login flow", "  "), "Every item of retrievalQueries must be non-blank: write each from the words "
                        + "and phrases that matter most to a part of the issue."),
                Arguments.of(nullQuery, "Every item of retrievalQueries must be non-blank: write each from the words and phrases that "
                        + "matter most to a part of the issue."),
                Arguments.of(List.of("login flow", "Q".repeat(301)), "retrievalQueries[1] must be at most 300 characters long; got 301."));
    }

    private static Consumer<ToolExecutionException> inCategory(ErrorCategory category) {
        return exception -> assertThat(exception.getErrorCategory()).isEqualTo(category);
    }

    private static ReviewFinding finding(FocusedReviewAgent.Severity severity, String problem) {
        return new ReviewFinding(severity, "Acceptance criteria", problem, "State it.", null, null);
    }

    private static OperationExecutionResult<ReviewFindings> findingOn(String focusArea) {
        return success(List.of(finding(MAJOR, "finding on " + focusArea)));
    }

    private static OperationExecutionResult<ReviewFindings> success(List<ReviewFinding> findings) {
        return new OperationExecutionResult<>(SUCCESS, "Execution successful", new ReviewFindings(null, findings));
    }

    private static OperationExecutionResult<ReviewFindings> failure(String message) {
        return new OperationExecutionResult<>(ERROR, message);
    }

    private static SequencedMap<String, Content> attachments(Map<String, Content> attachments) {
        return Collections.unmodifiableSequencedMap(new LinkedHashMap<>(attachments));
    }

    private static String textOf(Content content) {
        return ((TextContent) content).text();
    }
}
