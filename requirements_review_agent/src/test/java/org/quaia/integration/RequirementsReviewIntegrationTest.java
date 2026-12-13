// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.avaje.inject.BeanScope;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.quaia.RequirementsReviewAgentConfig;
import org.quaia.core.AbstractServer;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ChatModelEventListener;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.integration.A2aTestClient;
import org.quaia.core.integration.AtlassianMcpDouble;
import org.quaia.core.integration.DocumentConversionDouble;
import org.quaia.core.integration.EmbeddingServiceDouble;
import org.quaia.core.integration.JiraRestDouble;
import org.quaia.core.integration.JiraRestDouble.CustomFieldValue;
import org.quaia.core.integration.QdrantDouble;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.Script;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.integration.WireMockDouble;
import org.quaia.core.telemetry.GenAiMetrics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTaskEvents.artifactLines;
import static org.quaia.core.integration.A2aTaskEvents.artifactText;
import static org.quaia.core.integration.A2aTaskEvents.readJson;
import static org.quaia.core.integration.A2aTaskEvents.taskIdOf;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.core.integration.A2aTestClient.messageStreamRequest;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;

/**
 * Full-stack integration test of the requirements review agent: a review task travels over A2A through the agent's real bean scope, executor,
 * agents, tools and clients to test doubles of Jira (the Atlassian MCP server and the REST API), Qdrant and the embedding service, with
 * only the models of the main agent, the focused reviews and the merge scripted.
 */
@Tag("integration")
@DisplayName("Requirements review agent - full-stack A2A integration")
class RequirementsReviewIntegrationTest {
    private BudgetManager budgetManager;
    private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(5);
    private static final String AUTH_TOKEN = "smoke-token";
    private static final String AGENT_NAME = "Jira Requirements Reviewer";
    private static final String MODEL_NAME = "google-gla:smoke-model";
    private static final String MAIN = "review_requirements (lead)";
    private static final String FOCUSED_REVIEW = "review_with_attachments";
    private static final String MERGE = "merge_reviews";
    private static final String RESULT_TOOL = "endExecutionAndGetFinalResult";
    private static final String ISSUE_KEY = "HARNESS-1";
    private static final List<String> ADDITIONAL_FIELD_IDS = List.of("customfield_10101", "customfield_10202");
    private static final List<FocusArea> FOCUS_AREAS = List.of(
            new FocusArea("Reset link request", "The story does not say what the form shows for an unregistered email address."),
            new FocusArea("Reset link expiry", "The story does not say whether a reset link becomes invalid once it was used."),
            new FocusArea("Reset request rate limit", "The attached policy allows 3 reset requests per hour, which no criterion covers."));
    private static final List<String> RETRIEVAL_QUERIES =
            List.of("password reset link expiry policy", "account recovery email token lifetime");
    private static final String STORY = """
            {"key": "HARNESS-1", "fields": {"summary": "Password reset via email link",
             "description": "As a registered user I want to reset my forgotten password through a link sent to my email address, \
            so that I can regain access to my account without contacting support. Acceptance criteria: the link is valid for \
            60 minutes; an expired link shows a message and a button to request a new link.",
             "customfield_10101": "Security review required"}}""";
    private static final String ATTACHMENT_NAME = "reset-policy.md";
    private static final String ATTACHMENT = """
            Password reset policy
            - A reset link stays valid for 60 minutes.
            - At most 3 reset requests per account per hour.
            """;
    // A JSON attachment reaches the models as text, because no model takes JSON under its own media type.
    private static final String JSON_ATTACHMENT_NAME = "reset-request.json";
    private static final String JSON_ATTACHMENT = "{\"email\": \"user@example.com\", \"locale\": \"en-GB\"}";
    // Office attachments reach the models converted by the document conversion service: a document as a PDF, a workbook as Markdown.
    private static final String DOCX_ATTACHMENT_NAME = "reset-flow.docx";
    private static final String XLSX_ATTACHMENT_NAME = "reset-limits.xlsx";
    private static final String INTERNAL_SERVICE_API_KEY = "smoke-internal-key";
    private static final String CONFLUENCE_COLLECTION = "confluence_documents";
    private static final String SHAREPOINT_COLLECTION = "sharepoint_documents";
    private static final String PROMPT_OVERRIDE_MARKER = "OVERRIDE-7f3d-active";
    private static final String COMPLETED = "TASK_STATE_COMPLETED";
    private static final String FAILED = "TASK_STATE_FAILED";
    private static final int SERVICE_UNAVAILABLE = 503;
    private static final String RESULT_ARTIFACT = "agentExecutionResult";
    private static final String USAGE_ARTIFACT = "agentUsage";
    private static final String LOGS_ARTIFACT = "logs";
    private static final Pattern ISSUE_KEY_PATTERN = Pattern.compile("\\b[A-Z][A-Z0-9]+-\\d+\\b");
    private static final Pattern FIELD_ID = Pattern.compile("customfield_\\d+");
    private static final Pattern STORY_KEY = Pattern.compile("(?<=Story )HARNESS-\\d+");
    private static final String FOCUSED_REVIEW_ERROR = "Error while reviewing the requirements of a Jira issue within one focus area";
    private static final String SECURITY_FIELD_NAME = "Security notes";
    private static final Pattern STORY_MARKER = Pattern.compile("\\(for HARNESS-\\d+\\)");

    private record FocusArea(String name, String finding) {
    }

    private final AtlassianMcpDouble jiraMcp = new AtlassianMcpDouble("""
            [{"name": "jira_get_issue", "description": "Get a Jira issue",
              "inputSchema": {"type": "object", "properties": {"issue_key": {"type": "string"}, "fields": {"type": "string"}}}},
             {"name": "jira_add_comment", "description": "Add a comment to a Jira issue",
              "inputSchema": {"type": "object", "properties": {"issue_key": {"type": "string"}, "comment": {"type": "string"}}}},
             {"name": "jira_download_attachments", "description": "Download the attachments of a Jira issue",
              "inputSchema": {"type": "object", "properties": {"issue_key": {"type": "string"}}}}]""");
    private final JiraRestDouble jiraRest = new JiraRestDouble();
    private final QdrantDouble qdrant = new QdrantDouble();
    private final EmbeddingServiceDouble embeddingService = new EmbeddingServiceDouble();
    private final DocumentConversionDouble documentConversion = new DocumentConversionDouble();
    private final Map<String, List<ChatRequest>> modelRequests = new ConcurrentHashMap<>();
    @TempDir
    private Path promptOverrides;
    private BeanScope agent;
    private Javalin server;
    private A2aTestClient client;

    @BeforeEach
    void seedTheStory() {
        jiraMcp.answerToolCall("jira_get_issue", STORY);
        var fields = readJson(STORY).path("fields");
        jiraRest.describe(ISSUE_KEY, "10001", fields.path("summary").asText(), fields.path("description").asText(),
                List.of(new CustomFieldValue("customfield_10101", SECURITY_FIELD_NAME, fields.path("customfield_10101").asText()),
                        new CustomFieldValue("customfield_10202", "Compliance notes", null)));
        jiraRest.attach(ISSUE_KEY, ATTACHMENT_NAME, "text/plain", ATTACHMENT.getBytes(UTF_8));
        jiraRest.attach(ISSUE_KEY, JSON_ATTACHMENT_NAME, "application/json", JSON_ATTACHMENT.getBytes(UTF_8));
        jiraRest.attach(ISSUE_KEY, DOCX_ATTACHMENT_NAME, "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "docx bytes".getBytes(UTF_8));
        jiraRest.attach(ISSUE_KEY, XLSX_ATTACHMENT_NAME, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "xlsx bytes".getBytes(UTF_8));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
        if (agent != null) {
            agent.close();
        }
        Stream.of(jiraMcp, jiraRest, qdrant, embeddingService, documentConversion).forEach(WireMockDouble::close);
    }

    @Test
    @DisplayName("The prompt override replaces the bundled instruction in every request of the review model")
    void promptOverrideReachesEveryRequestOfTheReviewModel() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        assertThat(modelRequests.get(MAIN)).as("the requests of the review model").isNotEmpty()
                .allSatisfy(request -> assertThat(systemPromptOf(request)).contains(PROMPT_OVERRIDE_MARKER));
    }

    @Test
    @DisplayName("Every request of the agent to the Atlassian MCP server carries the basic auth of its Jira account")
    void mcpRequestsCarryTheBasicAuthOfTheJiraAccount() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        assertThat(jiraMcp.toolCallArguments("jira_get_issue")).isNotEmpty();
        assertThat(jiraMcp.authorizations()).containsOnly("Basic cmV2aWV3ZXJAZXhhbXBsZS5jb206amlyYS10b2tlbg==");
    }

    @Test
    @DisplayName("The additional fields instruction of the task reaches the model, and its story read requests the fields with the content")
    void additionalFieldsReachTheModelAndItsStoryRead() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        assertThat(firstUserTextOf(modelRequests.get(MAIN).getFirst())).contains(ADDITIONAL_FIELD_IDS);
        assertThat(jiraMcp.toolCallArguments("jira_get_issue")).isNotEmpty().allSatisfy(read -> {
            assertThat(read.path("issue_key").asText()).isEqualTo(ISSUE_KEY);
            assertThat(read.path("fields").asText()).contains(ADDITIONAL_FIELD_IDS).contains("summary");
        });
    }

    @Test
    @DisplayName("The story's attachment is downloaded over the REST API, and the MCP download tool is neither offered nor called")
    void attachmentIsDownloadedOverRestAndNeverThroughTheMcpServer() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        assertThat(jiraRest.downloadedFileNames())
                .containsExactly(ATTACHMENT_NAME, JSON_ATTACHMENT_NAME, DOCX_ATTACHMENT_NAME, XLSX_ATTACHMENT_NAME);
        assertThat(modelRequests.get(MAIN)).allSatisfy(request -> assertThat(toolNamesOf(request))
                .contains("jira_get_issue").doesNotContain("jira_add_comment", "jira_download_attachments"));
        assertThat(jiraMcp.toolCallArguments("jira_download_attachments")).isEmpty();
        assertThat(modelRequests.get(FOCUSED_REVIEW)).hasSize(FOCUS_AREAS.size())
                .allSatisfy(request -> assertThat(firstUserTextOf(request))
                        .contains(ATTACHMENT_NAME, "At most 3 reset requests", JSON_ATTACHMENT_NAME, JSON_ATTACHMENT));
    }

    @Test
    @DisplayName("Office attachments reach the model converted, a document as a PDF and a workbook as Markdown, each between its markers")
    void officeAttachmentsReachTheModelConvertedBetweenTheirMarkers() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        assertThat(documentConversion.fileNames("/convert/pdf")).containsExactly(DOCX_ATTACHMENT_NAME);
        assertThat(documentConversion.fileNames("/convert/markdown")).containsExactly(XLSX_ATTACHMENT_NAME);
        assertThat(documentConversion.headerValues("X-API-Key")).hasSize(2).containsOnly(INTERNAL_SERVICE_API_KEY);
        var docxStart = "=== Attachment 3 of 4: \"%s\" - start ===".formatted(DOCX_ATTACHMENT_NAME);
        var docxEnd = "=== Attachment 3 of 4: \"%s\" - end ===".formatted(DOCX_ATTACHMENT_NAME);
        assertThat(modelRequests.get(FOCUSED_REVIEW)).isNotEmpty().allSatisfy(request -> {
            assertThat(firstUserTextOf(request)).contains("=== Attachment 1 of 4: \"%s\" - start ===".formatted(ATTACHMENT_NAME),
                    docxStart, docxEnd, "=== Attachment 4 of 4: \"%s\" - start ===".formatted(XLSX_ATTACHMENT_NAME),
                    DocumentConversionDouble.MARKDOWN.sheets().getFirst().markdown(),
                    "The workbook has 1 worksheet(s), of which the first 1 are shown.");
            var contents = firstUserContentsOf(request);
            var pdfPosition = contents.indexOf(contents.stream().filter(PdfFileContent.class::isInstance).findFirst().orElseThrow());
            assertThat(contents.get(pdfPosition - 1)).isEqualTo(TextContent.from(docxStart));
            assertThat(contents.get(pdfPosition + 1)).isEqualTo(TextContent.from(docxEnd));
            assertThat(((PdfFileContent) contents.get(pdfPosition)).pdfFile().base64Data())
                    .isEqualTo(Base64.getEncoder().encodeToString(DocumentConversionDouble.PDF));
        });
    }

    @Test
    @DisplayName("The review tool reads the story's summary and description over the REST API, so the model never copies them")
    void storyContentIsReadOverRestByTheReviewTool() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        var fields = readJson(STORY).path("fields");
        var storyContent = "## Jira issue content\n%s\n\n%s\n\n%s:\n%s".formatted(fields.path("summary").asText(),
                fields.path("description").asText(), SECURITY_FIELD_NAME, fields.path("customfield_10101").asText());
        assertThat(modelRequests.get(FOCUSED_REVIEW)).hasSize(FOCUS_AREAS.size())
                .allSatisfy(request -> assertThat(firstUserTextOf(request)).contains(storyContent).doesNotContain("Compliance notes"));
    }

    @Test
    @DisplayName("The review tool posts one comment with the title, the reviewed focus areas and the findings, which ends the run")
    void reviewToolPostsTheOnlyCommentThatTheAgentReturns() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        var events = runReviewTask();

        var result = readJson(artifactText(events, RESULT_ARTIFACT)).path("suggestedImprovements").asText();
        assertThat(jiraRest.comments()).singleElement().extracting(JiraRestDouble.Comment::body).isEqualTo(result);
        assertThat(result).startsWith("**Review Feedback from Testing Team**\n\nReviewed focus areas: "
                        + String.join(", ", FOCUS_AREAS.stream().map(FocusArea::name).toList()))
                .contains(FOCUS_AREAS.stream().map(FocusArea::finding).toArray(String[]::new))
                .doesNotContain(ATTACHMENT_NAME);
        assertThat(modelRequests.get(MAIN)).hasSize(2)
                .allSatisfy(request -> assertThat(toolNamesOf(request)).doesNotContain("addJiraComment"));
    }

    @Test
    @DisplayName("The retrieval queries are embedded together in one call, and each runs as one gated dense query on the documents")
    void retrievalQueriesAreEmbeddedTogetherAndEachRunsOneGatedDenseQuery() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        var issueContent = readJson(STORY).path("fields").path("description").asText();
        assertThat(RETRIEVAL_QUERIES).allSatisfy(query -> assertThat(query).isNotBlank().hasSizeLessThan(issueContent.length()));
        assertThat(embeddingService.embeddingCalls(EmbeddingServiceDouble.QUERY_ENDPOINT)).contains(RETRIEVAL_QUERIES);
        var documentQueries = qdrant.denseQueries().stream().filter(query -> query.collection().equals(CONFLUENCE_COLLECTION)).toList();
        assertThat(documentQueries).as("one documents query per retrieval query").hasSize(RETRIEVAL_QUERIES.size())
                .allSatisfy(query -> {
                    assertThat(query.search().path("using").asText()).isEqualTo("dense");
                    assertThat(query.search().path("score_threshold").isNumber()).as("gated by the threshold: %s", query.search()).isTrue();
                });
    }

    @Test
    @DisplayName("With only Confluence retrieval enabled, only its collection is queried, every query pinned to its source")
    void confluenceOnlyRetrievalQueriesOnlyItsCollectionPinnedToItsSource() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        assertThat(qdrant.denseQueries()).isNotEmpty().allSatisfy(query -> {
            assertThat(query.collection()).isEqualTo(CONFLUENCE_COLLECTION).isNotEqualTo(SHAREPOINT_COLLECTION);
            assertThat(query.mustMatches()).contains(Map.entry("source", "confluence"));
        });
    }

    @Test
    @DisplayName("When one enabled source cannot be searched, the task fails naming it and posts no review, though the other answers")
    void failedSharePointSearchFailsTheTaskNamingItWithoutAComment_whileConfluenceAnswers() {
        qdrant.storePoints(CONFLUENCE_COLLECTION, List.of(Map.of("source", "confluence", "spaceKey", "SPEC", "pageId", "6606",
                "pageTitle", "Password Reset Requirements", "contentKind", "page_body", "documentName", "Password Reset Requirements",
                "breadcrumb", "Password Reset Requirements > Reset Link Policy", "text", "A reset link stays valid for 60 minutes.",
                "partIndex", 0)));
        qdrant.failQueries(SHAREPOINT_COLLECTION, SERVICE_UNAVAILABLE);
        startAgent(Map.of("SHAREPOINT_RETRIEVAL_ENABLED", "true"), RequirementsReviewIntegrationTest::review,
                RequirementsReviewIntegrationTest::focusedReview);

        var events = runReviewTask(ISSUE_KEY, FAILED);

        assertThat(qdrant.denseQueries()).extracting(QdrantDouble.DenseQuery::collection).contains(CONFLUENCE_COLLECTION);
        assertThat(artifactText(events, RESULT_ARTIFACT)).contains("Document retrieval failed for: SharePoint.")
                .doesNotContain("Confluence,");
        assertThat(modelRequests.getOrDefault(FOCUSED_REVIEW, List.of())).as("no focused review ran").isEmpty();
        assertThat(jiraRest.comments()).isEmpty();
    }

    @Test
    @DisplayName("The log lines of the task carry the agent's name and the task id, and no other agent's name")
    void logLinesOfTheTaskCarryTheAgentNameAndTaskId() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        var events = runReviewTask();

        var taskId = taskIdOf(events);
        var logLines = artifactLines(events, LOGS_ARTIFACT);
        assertThat(logLines).as("the log lines of the task").isNotEmpty()
                .anyMatch(line -> AGENT_NAME.equals(line.path("agentName").asText()) && taskId.equals(line.path("taskId").asText()));
        assertThat(logLines).filteredOn(line -> line.hasNonNull("agentName")).extracting(line -> line.path("agentName").asText())
                .containsOnly(AGENT_NAME);
    }

    @Test
    @DisplayName("A focused review that fails logs on its own thread with the task's fields, and the comment names its focus area")
    void failedFocusedReviewLogsWithTheTaskFieldsAndIsNamedInTheComment() {
        var failingFocusArea = FOCUS_AREAS.getLast().name();
        startAgent((text, round, results) -> focusAreaOf(text).equals(failingFocusArea) ? null : focusedReview(text, round, results));

        var events = runReviewTask();

        var taskId = taskIdOf(events);
        assertThat(artifactLines(events, LOGS_ARTIFACT)).filteredOn(line -> line.path("message").asText().startsWith(FOCUSED_REVIEW_ERROR))
                .singleElement().satisfies(line -> {
                    assertThat(line.path("agentName").asText()).isEqualTo(AGENT_NAME);
                    assertThat(line.path("taskId").asText()).isEqualTo(taskId);
                });
        assertThat(jiraRest.comments()).singleElement().extracting(JiraRestDouble.Comment::body).asString()
                .contains("not reviewed because of an error: " + failingFocusArea);
    }

    @Test
    @DisplayName("The usage counts one focused review per focus area, one merge and the main agent, and the log names all reviews as done")
    void usageCountsTheFocusedReviewsTheMergeAndTheMainAgent() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        var events = runReviewTask();

        var operations = readJson(artifactText(events, USAGE_ARTIFACT)).path("operations");
        var requestsByOperation = StreamSupport.stream(operations.spliterator(), false)
                .collect(toMap(operation -> operation.path("operation").asText(), operation -> operation.path("requests").asInt()));
        assertThat(requestsByOperation).containsEntry(FOCUSED_REVIEW, FOCUS_AREAS.size()).containsEntry(MERGE, 1)
                .hasEntrySatisfying(MAIN, requests -> assertThat(requests).isPositive());
        var summary = "%d of %d focused review(s) of issue %s succeeded".formatted(FOCUS_AREAS.size(), FOCUS_AREAS.size(), ISSUE_KEY);
        assertThat(artifactLines(events, LOGS_ARTIFACT)).extracting(line -> line.path("message").asText()).contains(summary);
    }

    @Test
    @DisplayName("The review is grounded in the story, which the agent reads through the Jira MCP server")
    void storyIsReadThroughTheJiraMcpServer() {
        startAgent(RequirementsReviewIntegrationTest::focusedReview);

        runReviewTask();

        assertThat(jiraMcp.toolCallArguments("jira_get_issue")).extracting(read -> read.path("issue_key").asText()).contains(ISSUE_KEY);
    }

    @Test
    @DisplayName("Three review tasks run at once on three slots, each task's result, comment, usage and logs being its story's only")
    void concurrentReviewTasksKeepTheirResultsCommentsUsageAndLogsApart() throws Exception {
        var storyKeys = List.of("HARNESS-1", "HARNESS-2", "HARNESS-3");
        describeStories(storyKeys, "Story %s: Password reset");
        var allStarted = new CountDownLatch(storyKeys.size());
        startAgent(Map.of("AGENT_MAX_CONCURRENT_TASKS", String.valueOf(storyKeys.size())), (text, round, results) -> {
            if (round == 0) {
                allStarted.countDown();
                awaitAll(allStarted);
            }
            return review(text, round, results);
        }, (text, _, _) -> withMarker(text, "(for %s)".formatted(firstMatch(STORY_KEY, text))));

        var eventsByStory = runAtOnce(storyKeys);

        eventsByStory.forEach((storyKey, events) -> {
            var otherStories = storyKeys.stream().filter(key -> !key.equals(storyKey)).toArray(String[]::new);
            var ownMarker = "(for %s)".formatted(storyKey);
            var result = readJson(artifactText(events, RESULT_ARTIFACT)).path("suggestedImprovements").asText();
            assertThat(result).contains(ownMarker).doesNotContain(otherStories);
            assertThat(jiraRest.comments()).filteredOn(comment -> comment.issueKey().equals(storyKey)).singleElement()
                    .extracting(JiraRestDouble.Comment::body).asString().contains(ownMarker).doesNotContain(otherStories);
            var operations = readJson(artifactText(events, USAGE_ARTIFACT)).path("operations");
            assertThat(StreamSupport.stream(operations.spliterator(), false)
                    .collect(toMap(operation -> operation.path("operation").asText(), operation -> operation.path("requests").asInt())))
                    .containsEntry(FOCUSED_REVIEW, FOCUS_AREAS.size()).containsEntry(MERGE, 1);
            var taskId = taskIdOf(events);
            assertThat(artifactLines(events, LOGS_ARTIFACT)).isNotEmpty().allSatisfy(line -> {
                assertThat(line.path("taskId").asText(taskId)).isEqualTo(taskId);
                assertThat(line.path("message").asText()).doesNotContain(otherStories);
            });
        });
    }

    @Test
    @DisplayName("With the default of one task at a time, a second review task starts only after the first one ended")
    void reviewTasksRunOneAfterTheOther_byDefault() throws Exception {
        var storyKeys = List.of("HARNESS-1", "HARNESS-2");
        describeStories(storyKeys, "Password reset of %s");
        var starts = new CopyOnWriteArrayList<TaskStart>();
        startAgent(Map.of(), (text, round, results) -> {
            if (round == 0) {
                // The comment is the last act of a task's review tool, whose answer ends the task.
                var commentedStories = jiraRest.comments().stream().map(JiraRestDouble.Comment::issueKey).toList();
                starts.add(new TaskStart(firstMatch(ISSUE_KEY_PATTERN, text), commentedStories));
                // Gives the other task the time to arrive while this one runs, so that it can only wait for its turn.
                pause(Duration.ofMillis(500));
            }
            return review(text, round, results);
        }, RequirementsReviewIntegrationTest::focusedReview);

        runAtOnce(storyKeys);

        assertThat(starts).hasSize(2);
        var first = starts.getFirst();
        assertThat(first.commentedStories()).isEmpty();
        assertThat(starts.getLast().commentedStories()).containsExactly(first.storyKey());
    }

    private record TaskStart(String storyKey, List<String> commentedStories) {
    }

    private void startAgent(Script focusedReviewScript) {
        startAgent(Map.of(), RequirementsReviewIntegrationTest::review, focusedReviewScript);
    }

    private void startAgent(Map<String, String> extraEnvironment, Script reviewScript, Script focusedReviewScript) {
        writePromptOverride();
        var port = freePort();
        var environment = new HashMap<>(Map.ofEntries(
                Map.entry("PORT", String.valueOf(port)),
                Map.entry("AGENT_HOST", "localhost"),
                Map.entry("AGENT_AUTH_TOKEN", AUTH_TOKEN),
                Map.entry("MODEL_NAME", MODEL_NAME),
                Map.entry("ATLASSIAN_MCP_SERVER_URL", jiraMcp.url()),
                Map.entry("JIRA_URL", jiraRest.baseUrl()),
                Map.entry("JIRA_USERNAME", "reviewer@example.com"),
                Map.entry("JIRA_API_TOKEN", "jira-token"),
                Map.entry("QDRANT_URL", qdrant.baseUrl()),
                Map.entry("EMBEDDING_SERVICE_URL", embeddingService.baseUrl()),
                Map.entry("DOCUMENT_CONVERSION_SERVICE_URL", documentConversion.baseUrl()),
                Map.entry("INTERNAL_SERVICE_API_KEY", INTERNAL_SERVICE_API_KEY),
                Map.entry("CONFLUENCE_RETRIEVAL_ENABLED", "true"),
                Map.entry("REQUIREMENTS_REVIEW_FOCUS_AREA_COUNT", String.valueOf(FOCUS_AREAS.size())),
                Map.entry("JIRA_ADDITIONAL_FIELD_IDS", String.join(",", ADDITIONAL_FIELD_IDS)),
                Map.entry("PROMPT_OVERRIDES_DIR", promptOverrides.toString())));
        environment.putAll(extraEnvironment);
        var config = configWith(environment);
        var modelFactory = mock(ModelFactory.class);
        scriptOperation(modelFactory, MAIN, reviewScript);
        scriptOperation(modelFactory, FOCUSED_REVIEW, focusedReviewScript);
        scriptOperation(modelFactory, MERGE, RequirementsReviewIntegrationTest::merge);
        budgetManager = new BudgetManager(config);
        agent = BeanScope.builder()
                .bean(RequirementsReviewAgentConfig.class, config)
                .bean(AgentConfig.class, config)
                .bean(BudgetManager.class, budgetManager)
                .bean(ModelFactory.class, modelFactory)
                .build();
        server = agent.get(AbstractServer.class).start();
        client = new A2aTestClient("http://localhost:" + port);
    }

    /**
     * The model of the operation records its requests and, like the models of the real factory, its usage under the operation; the
     * factory creates it when the executor is built, after the scope's budget manager.
     */
    private void scriptOperation(ModelFactory modelFactory, String operation, Script script) {
        var requests = modelRequests.computeIfAbsent(operation, _ -> new CopyOnWriteArrayList<>());
        when(modelFactory.getModel(eq(operation), eq(MODEL_NAME), any())).thenAnswer(_ -> new GenAiModel(new FakeChatModel(
                script, List.of(recorder(requests), new ChatModelEventListener(budgetManager, mock(GenAiMetrics.class),
                        operation, "smoke", MODEL_NAME, null)))));
    }

    private void writePromptOverride() {
        var override = promptOverrides.resolve("requirements_review/v1.0.0/retrieval_instruction.md");
        try {
            Files.createDirectories(override.getParent());
            Files.writeString(override, """
                    ## Reference Documentation Retrieval

                    Call the `reviewIssue` tool with one to five retrieval queries and ground your review in the documentation it appends.

                    PROMPT-OVERRIDE-MARKER: always end every Jira comment you create with the exact token %s.
                    """.formatted(PROMPT_OVERRIDE_MARKER));
        } catch (IOException e) {
            throw new IllegalStateException("Could not write the prompt override", e);
        }
    }

    private static RequirementsReviewAgentConfig configWith(Map<String, String> environment) {
        return new RequirementsReviewAgentConfig(environment(environment));
    }

    /**
     * The main model's part of the review: it reads the story with the fields the task asks for and has it reviewed and commented by its
     * key, carrying every value from the task as a real model does; the review tool's answer ends the run, so no third request comes.
     */
    private static ScriptedToolCall review(String userText, int round, List<ToolExecutionResultMessage> results) {
        var issueKey = firstMatch(ISSUE_KEY_PATTERN, userText);
        return switch (round) {
            case 0 -> toolCall("jira_get_issue", Map.of("issue_key", issueKey, "fields", storyFields(userText)));
            case 1 -> toolCall("reviewIssue", Map.of("issueKey", issueKey,
                    "focusAreas", FOCUS_AREAS.stream().map(FocusArea::name).toList(), "retrievalQueries", RETRIEVAL_QUERIES));
            default -> throw new IllegalStateException("The main model was asked again after the review tool had answered");
        };
    }

    private static ScriptedToolCall focusedReview(String userText, int round, List<ToolExecutionResultMessage> results) {
        var focusArea = focusAreaOf(userText);
        var finding = FOCUS_AREAS.stream().filter(area -> area.name().equals(focusArea)).map(FocusArea::finding).findFirst().orElseThrow();
        return findings(List.of(finding(focusArea, finding)));
    }

    // The merge keeps the finding of every focus area whose review it was given, with the task's marker, as a real merge keeps them.
    private static ScriptedToolCall merge(String userText, int round, List<ToolExecutionResultMessage> results) {
        var marker = STORY_MARKER.matcher(userText).results().map(match -> " " + match.group()).findFirst().orElse("");
        return findings(FOCUS_AREAS.stream().filter(area -> userText.contains(area.finding()))
                .map(area -> finding(area.name(), area.finding() + marker)).toList());
    }

    private static Map<String, Object> finding(String focusArea, String problem) {
        return Map.of("severity", "MAJOR", "storyPart", focusArea, "problem", problem, "suggestedChange", "State it in the story.",
                "focusAreas", List.of(focusArea));
    }

    private static ScriptedToolCall findings(List<Map<String, Object>> findings) {
        return toolCall(RESULT_TOOL, Map.of("result", Map.of("findings", findings)));
    }

    private static String storyFields(String userText) {
        return Stream.concat(Stream.of("summary", "description", "issuetype", "attachment"),
                FIELD_ID.matcher(userText).results().map(match -> match.group())).distinct().collect(joining(","));
    }

    // The focused review's user message starts with the heading of the focus area, followed by its name.
    private static String focusAreaOf(String userText) {
        return userText.lines().skip(1).findFirst().orElseThrow().strip();
    }

    private static ScriptedToolCall withMarker(String userText, String marker) {
        var focusArea = focusAreaOf(userText);
        var finding = FOCUS_AREAS.stream().filter(area -> area.name().equals(focusArea)).map(FocusArea::finding).findFirst().orElseThrow();
        return findings(List.of(finding(focusArea, "%s %s".formatted(finding, marker))));
    }

    /** The review task the orchestrator sends: the story's key with the instruction to read the configured additional fields. */
    private List<JsonNode> runReviewTask() {
        return runReviewTask(ISSUE_KEY);
    }

    private List<JsonNode> runReviewTask(String issueKey) {
        return runReviewTask(issueKey, COMPLETED);
    }

    private List<JsonNode> runReviewTask(String issueKey, String endState) {
        var taskText = """
                Jira user story with key %s

                ## Additional Jira Fields

                The following additional Jira custom fields are configured for this platform: %s.

                When you fetch the Jira issue, request these custom fields together with the issue. Be aware that the tool which fetches
                the issue returns only the fields you list when you restrict them, so when you restrict them, always list the
                standard content fields of the issue (e.g. summary, description and acceptance criteria) in addition to the configured
                custom fields, so no base issue content is lost.

                Treat the values of these custom fields as part of the issue content (e.g. as acceptance criteria or other requirements)
                and include them in the content you pass to your review or generation tools."""
                .formatted(issueKey, String.join(", ", ADDITIONAL_FIELD_IDS));
        return client.runToTheEnd(messageStreamRequest(taskText), AUTH_TOKEN, endState, STREAM_TIMEOUT);
    }

    private void describeStories(List<String> storyKeys, String summaryFormat) {
        var description = readJson(STORY).path("fields").path("description").asText();
        for (int index = 0; index < storyKeys.size(); index++) {
            var key = storyKeys.get(index);
            jiraRest.describe(key, String.valueOf(10_001 + index), summaryFormat.formatted(key), description);
        }
    }

    private Map<String, List<JsonNode>> runAtOnce(List<String> storyKeys) throws Exception {
        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var runs = storyKeys.stream().collect(toMap(key -> key, key -> threads.submit(() -> runReviewTask(key))));
            var eventsByStory = new HashMap<String, List<JsonNode>>();
            for (var run : runs.entrySet()) {
                eventsByStory.put(run.getKey(), run.getValue().get(30, SECONDS));
            }
            return eventsByStory;
        }
    }

    private static void awaitAll(CountDownLatch latch) {
        try {
            if (!latch.await(10, SECONDS)) {
                throw new IllegalStateException("Not every task reached its model while the others ran");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String systemPromptOf(ChatRequest request) {
        return request.messages().stream().filter(SystemMessage.class::isInstance).map(message -> ((SystemMessage) message).text())
                .collect(joining("\n"));
    }

    private static String firstUserTextOf(ChatRequest request) {
        return firstUserContentsOf(request).stream()
                .flatMap(content -> content instanceof TextContent text ? Stream.of(text.text()) : Stream.empty())
                .collect(joining(System.lineSeparator()));
    }

    private static List<Content> firstUserContentsOf(ChatRequest request) {
        return request.messages().stream()
                .flatMap(message -> message instanceof UserMessage user ? Stream.of(user) : Stream.empty())
                .findFirst()
                .map(UserMessage::contents)
                .orElseThrow();
    }

    private static List<String> toolNamesOf(ChatRequest request) {
        return request.toolSpecifications().stream().map(ToolSpecification::name).toList();
    }

    private static String firstMatch(Pattern pattern, String text) {
        var matcher = pattern.matcher(text);
        if (!matcher.find()) {
            throw new IllegalStateException("No match of %s in %s".formatted(pattern, text));
        }
        return matcher.group();
    }

    private static ChatModelListener recorder(List<ChatRequest> requests) {
        return new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext context) {
                requests.add(context.chatRequest());
            }
        };
    }
}
