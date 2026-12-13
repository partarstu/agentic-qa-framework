// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import org.quaia.core.integration.QdrantDouble.DenseQuery;
import java.util.stream.Stream;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.quaia.core.integration.DocumentConversionDouble;
import org.quaia.core.integration.ZephyrDouble;
import org.quaia.core.integration.ZephyrDouble.TestCase;

import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;

import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.a2a.BoundedTaskExecutor.RESULT_ARTIFACT;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.HIGH;
import static org.quaia.core.integration.A2aTaskEvents.artifactText;
import static org.quaia.core.integration.A2aTaskEvents.readJson;
import static org.quaia.integration.DesignAgentStack.INTERNAL_SERVICE_API_KEY;
import static org.quaia.integration.DesignAgentStack.TEST_CASES_COLLECTION;
import static org.quaia.integration.DesignAgentStack.DOCX_ATTACHMENT_NAME;
import static org.quaia.integration.DesignAgentStack.XLSX_ATTACHMENT_NAME;
import static org.quaia.integration.DesignAgentStack.firstUserContentsOf;
import static org.quaia.integration.DesignAgentStack.firstUserTextOf;
import static org.quaia.integration.DesignAgentStack.systemPromptOf;
import static org.quaia.integration.DesignScripts.ADDITIONAL_FIELD_IDS;
import static org.quaia.integration.DesignScripts.BUSINESS_RULE;
import static org.quaia.integration.DesignScripts.PROJECT_KEY;
import static org.quaia.integration.DesignScripts.STORY_COMMENT;
import static org.quaia.integration.DesignScripts.TEST_CASE_NAMES;

/**
 * Full-stack integration test of the test case design: a design task travels over A2A through the agent's real bean scope, executor, sub-agents,
 * tools and clients to the doubles of Jira, Zephyr, Qdrant, the embedding service and the orchestrator's delegation endpoint, with every
 * model scripted, the stack's prompt overrides forcing a high finding in every review and an iteration limit of two.
 */
@Tag("integration")
@DisplayName("Test case design agent - full-stack integration")
class TestCaseDesignIntegrationTest {
    private static final String USAGE_ARTIFACT = "agentUsage";
    private static final String TEST_CASE_REVIEW = "review_test_cases_with_attachments";
    private static final String REVIEW_HEADER = "Review iterations: 2, stop reason: iteration limit.";
    private static final String HIGH_FINDING = "[HIGH]";
    private static final String DUPLICATE_CHECK_HEADING = "<p><b>Duplicate check</b></p>";
    private static final String DRAFT_ID_PREFIX = "DRAFT-";
    private static final String FORCED_HIGH_FINDING = "report at least one finding of high severity";
    private static final String MAIN = "design_test_cases (lead)";
    private static final Set<String> DELEGATED_OPERATIONS = Set.of("extract_acceptance_criteria", "generate_test_steps",
            "create_test_cases", "review_test_cases_with_attachments", "review_test_suite", "fix_test_case", "judge_test_case_duplicates");
    private static final List<String> TOKEN_COUNTERS = List.of("uncachedInputTokens", "cacheReadTokens", "cacheWriteTokens",
            "outputTokens");

    private DesignAgentStack stack;

    @BeforeEach
    void startTheAgent() {
        stack = new DesignAgentStack();
    }

    @AfterEach
    void stopTheAgent() {
        stack.close();
    }

    @Test
    @DisplayName("A design task completes with the saved test cases, the two review iterations and the iteration limit as its result")
    void designTaskCompletesWithTheSavedTestCasesAsItsResult() {
        var events = stack.runDesign();

        var result = readJson(artifactText(events, RESULT_ARTIFACT));
        assertThat(result.path("testCaseKeys").valueStream().map(JsonNode::asText)).containsExactly("HARNESS-T1", "HARNESS-T2");
        assertThat(result.path("iterations").asInt()).isEqualTo(2);
        assertThat(result.path("stopReason").asText()).isEqualTo("iteration_limit");
    }

    @Test
    @DisplayName("Every test case is created with its steps and story link before any test case is labelled, commented or moved")
    void everyTestCaseIsSavedBeforeAnyTestCaseIsUpdated() {
        stack.runDesign();

        var writes = stack.zephyr.writes();
        assertThat(writes).filteredOn(write -> write.startsWith("POST /testcases")).as("two creations, two steps and two story links")
                .hasSize(6);
        var firstUpdate = writes.indexOf(writes.stream().filter(write -> write.startsWith("PUT ")).findFirst().orElseThrow());
        assertThat(writes.subList(firstUpdate, writes.size())).noneMatch(write -> write.startsWith("POST "));
    }

    @Test
    @DisplayName("A publish whose steps write got no answer is repeated by the lead and completes the created test case in place")
    void publishThatGotNoAnswerIsResumedWithoutASecondCopy() {
        stack.zephyr.failRequests("POST", "/testcases/[^/]+/teststeps", 0, 1);

        var events = stack.runDesign();

        var result = readJson(artifactText(events, RESULT_ARTIFACT));
        assertThat(result.path("testCaseKeys").valueStream().map(JsonNode::asText)).containsExactly("HARNESS-T1", "HARNESS-T2");
        assertThat(stack.zephyr.creationCount()).isEqualTo(2);
        assertThat(stack.zephyr.testCases()).allSatisfy(testCase -> {
            assertThat(testCase.steps()).isNotEmpty();
            assertThat(testCase.statusName()).isEqualTo("Review Complete");
            assertThat(testCase.reviewComments().split("Test case review", -1)).hasSize(2);
        });
        assertThat(stack.zephyr.issueLinks()).extracting(ZephyrDouble.IssueLink::testCaseKey).containsExactly("HARNESS-T1", "HARNESS-T2");
    }

    @Test
    @DisplayName("Every saved test case gets its final review as a comment: the header with the stop reason, then its tagged findings")
    void reviewCommentIsAddedToEveryTestCase() {
        stack.runDesign();

        assertThat(stack.zephyr.testCases()).isNotEmpty().extracting(TestCase::reviewComments)
                .allSatisfy(comment -> assertThat(comment).startsWith("<p><b>Test case review</b><br>")
                        .contains("stop reason: ", "<li><b>[HIGH]"));
    }

    @Test
    @DisplayName("With the stack's override forcing a high finding in every review, the design runs one fix cycle up to its limit of two")
    void designRanTheWholeLoopUpToTheIterationLimit() {
        stack.runDesign();

        assertThat(stack.requestsOf(TEST_CASE_REVIEW)).hasSize(2 * TEST_CASE_NAMES.size())
                .allSatisfy(request -> assertThat(systemPromptOf(request)).contains(FORCED_HIGH_FINDING));
        assertThat(stack.requestsOf("fix_test_case")).hasSize(TEST_CASE_NAMES.size());
        assertThat(stack.zephyr.testCases()).isNotEmpty().extracting(TestCase::reviewComments)
                .allSatisfy(comment -> assertThat(comment).contains(REVIEW_HEADER, HIGH_FINDING));
    }

    @Test
    @DisplayName("Every review comment ends with the duplicate check, which renders the judge's partial overlap with an indexed test case")
    void reviewCommentCarriesTheDuplicateCheck() {
        stack.runDesign();

        assertThat(stack.zephyr.testCases()).isNotEmpty().extracting(TestCase::reviewComments).allSatisfy(comment -> {
            assertThat(comment).contains(DUPLICATE_CHECK_HEADING);
            assertThat(comment.substring(comment.indexOf(DUPLICATE_CHECK_HEADING)))
                    .contains("Partially overlapping with:", "HARNESS-T100");
        });
    }

    @Test
    @DisplayName("Each review round searches the project once per new or changed test case, by a gated dense query that excludes the draft")
    void designCheckedEachNewOrChangedTestCaseForDuplicatesInEachRound() {
        stack.runDesign();

        var searches = stack.qdrant.denseQueries().stream().filter(query -> query.collection().equals(TEST_CASES_COLLECTION)).toList();
        assertThat(searches).allSatisfy(search -> {
            assertThat(search.mustMatches()).containsEntry("projectKey", PROJECT_KEY);
            assertThat(search.search().path("using").asText()).isEqualTo("dense");
            assertThat(search.search().path("score_threshold").isNumber()).as("gated by the threshold: %s", search.search()).isTrue();
        });
        var searchedDrafts = searches.stream().flatMap(TestCaseDesignIntegrationTest::excludedValues).toList();
        // The stack's forced finding changes every test case in the first round, so the second round checks each of them again.
        assertThat(searchedDrafts).hasSize(2 * TEST_CASE_NAMES.size())
                .allSatisfy(draft -> assertThat(draft).startsWith(DRAFT_ID_PREFIX));
        assertThat(searchedDrafts.subList(0, TEST_CASE_NAMES.size())).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(searchedDrafts.subList(TEST_CASE_NAMES.size(), searchedDrafts.size()));
    }

    @Test
    @DisplayName("Office attachments reach the review converted, a document as a PDF and a workbook as Markdown, between their markers")
    void officeAttachmentsReachTheReviewConvertedBetweenTheirMarkers() {
        stack.runDesign();

        assertThat(stack.documentConversion.fileNames("/convert/pdf")).containsExactly(DOCX_ATTACHMENT_NAME);
        assertThat(stack.documentConversion.fileNames("/convert/markdown")).containsExactly(XLSX_ATTACHMENT_NAME);
        assertThat(stack.documentConversion.headerValues("X-API-Key")).hasSize(2).containsOnly(INTERNAL_SERVICE_API_KEY);
        var docxStart = "=== Attachment 3 of 4: \"%s\" - start ===".formatted(DOCX_ATTACHMENT_NAME);
        assertThat(stack.requestsOf(TEST_CASE_REVIEW)).isNotEmpty().allSatisfy(request -> {
            assertThat(firstUserTextOf(request)).contains(docxStart, "=== Attachment 4 of 4: \"%s\" - start ===".formatted(
                    XLSX_ATTACHMENT_NAME), DocumentConversionDouble.MARKDOWN.sheets().getFirst().markdown());
            var contents = firstUserContentsOf(request);
            assertThat(contents).filteredOn(PdfFileContent.class::isInstance).singleElement().satisfies(pdf -> {
                assertThat(contents.get(contents.indexOf(pdf) - 1)).isEqualTo(TextContent.from(docxStart));
                assertThat(((PdfFileContent) pdf).pdfFile().base64Data())
                        .isEqualTo(Base64.getEncoder().encodeToString(DocumentConversionDouble.PDF));
            });
        });
    }

    @Test
    @DisplayName("The story read over Jira REST reaches the sub-agents with its configured fields by name, and its comment reaches no model")
    void storyReachesTheSubAgentsWithItsConfiguredFields_andItsCommentReachesNoModel() {
        stack.runDesign();

        assertThat(stack.requestsOf("extract_acceptance_criteria")).isNotEmpty().allSatisfy(request -> assertThat(firstUserTextOf(request))
                .contains("Business rules:\n%s".formatted(BUSINESS_RULE)));
        assertThat(stack.allRequests()).isNotEmpty().allSatisfy(request -> assertThat(request.messages().toString())
                .doesNotContain(STORY_COMMENT));
    }

    @Test
    @DisplayName("The design's lead is offered no tool of the Atlassian MCP server")
    void leadIsOfferedNoToolOfTheMcpServer() {
        stack.runDesign();

        assertThat(stack.requestsOf(MAIN)).isNotEmpty().allSatisfy(request -> assertThat(request.toolSpecifications())
                .extracting(ToolSpecification::name).noneMatch(name -> name.startsWith("jira_")));
        assertThat(systemPromptOf(stack.requestsOf(MAIN).getFirst())).doesNotContain(ADDITIONAL_FIELD_IDS);
    }

    @Test
    @DisplayName("The design's models run with thinking on at the default level")
    void designModelsRunWithThinkingOnAtTheDefaultLevel() {
        stack.runDesign();

        assertThat(stack.settingsOf(MAIN)).isNotEmpty().allSatisfy(settings -> assertThat(settings.thinkingEffort()).isEqualTo(HIGH));
    }

    @Test
    @DisplayName("The usage artifact counts every operation with its token split, and its totals include them all")
    void usageArtifactCarriesPerOperationCounters() {
        var events = stack.runDesign();

        var usage = readJson(artifactText(events, USAGE_ARTIFACT));
        var operations = StreamSupport.stream(usage.path("operations").spliterator(), false)
                .collect(toMap(operation -> operation.path("operation").asText(), operation -> operation));
        var expected = new HashSet<>(DELEGATED_OPERATIONS);
        expected.addAll(List.of(MAIN, "classify_test_cases"));
        assertThat(operations.keySet()).containsAll(expected);
        assertThat(operations.values()).allSatisfy(operation -> {
            assertThat(operation.path("requests").asInt()).isPositive();
            assertThat(TOKEN_COUNTERS).allSatisfy(counter -> assertThat(operation.has(counter)).as("%s of %s", counter, operation)
                    .isTrue());
        });
        assertThat(usage.path("requests").asInt()).isEqualTo(sum(operations, "requests"));
        assertThat(usage.path("inputTokens").asInt()).isEqualTo(sum(operations, "uncachedInputTokens")
                + sum(operations, "cacheReadTokens") + sum(operations, "cacheWriteTokens"));
        assertThat(usage.path("outputTokens").asInt()).isEqualTo(sum(operations, "outputTokens"));
    }

    private static int sum(Map<String, JsonNode> operations, String counter) {
        return operations.values().stream().mapToInt(operation -> operation.path(counter).asInt()).sum();
    }

    private static Stream<String> excludedValues(DenseQuery search) {
        return search.search().path("filter").path("must_not").valueStream()
                .map(condition -> condition.path("match").path("value").asText());
    }
}
