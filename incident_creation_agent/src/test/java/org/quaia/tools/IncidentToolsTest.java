// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.service.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.IncidentCreationAgentConfig;
import org.quaia.agents.DuplicateDetectionAgent;
import org.quaia.agents.DuplicateDetectionAgent.DuplicateDetectionResult;
import org.quaia.core.a2a.TaskRequest;
import org.quaia.core.a2a.TaskRequest.Attachment;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.config.DocumentRetrievalSettings;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;
import org.quaia.core.dto.JiraIssue;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.testmanagement.ZephyrClient;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchAny;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

@ExtendWith(MockitoExtension.class)
class IncidentToolsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INCIDENT = """
            {"projectKey": "PROJ", "testCase": {"key": "PROJ-T1", "name": "Login"}, "testExecutionResult": "Failed with NPE",
             "testStepResults": [], "systemDescription": "Win10", "issuePriorityFieldId": "priority"}""";
    private static final List<String> TERMINAL_STATUSES = List.of("Closed", "Done");
    private static final String LINKED_ISSUES_JQL = "issue in (10001, 10002, 10004, 10005)";

    @Mock
    private IncidentCreationAgentConfig config;
    @Mock
    private ZephyrClient testManagement;
    @Mock
    private VectorSearch vectorSearch;
    @Mock
    private JiraRestClient jira;
    @Mock
    private DuplicateDetectionAgent duplicateDetector;
    @Captor
    private ArgumentCaptor<VectorQuery> queryCaptor;
    @Captor
    private ArgumentCaptor<List<Content>> detectorInputCaptor;
    @Captor
    private ArgumentCaptor<List<FileArtifact>> uploadCaptor;

    @BeforeEach
    void setUp() {
        lenient().when(config.getTerminalStatuses()).thenReturn(TERMINAL_STATUSES);
        lenient().when(config.qdrant()).thenReturn(new QdrantSettings(null, Optional.empty(), null, "jira_issues", null, null, null, null,
                0));
        lenient().when(config.getJiraBugIssueType()).thenReturn("Bug");
        lenient().when(config.documentRetrieval()).thenReturn(new DocumentRetrievalSettings(false, false, 5, 0.0, 0));
        lenient().when(config.getMinSimilarityScore()).thenReturn(0.75);
    }

    @Nested
    class SearchDuplicateCandidates {

        @Test
        void searchDuplicateCandidates_shouldSearchTheOpenBugsOfTheProjectLikeStoredIssues() throws IOException {
            when(vectorSearch.search(queryCaptor.capture())).thenReturn(List.of(hit("""
                    {"id": 10001, "key": "BUG-1", "summary": "Similar NPE in login flow", "description": "Similar NPE",
                     "issueType": "Bug", "status": "Open", "projectKey": "PROJ"}""")));

            var candidates = tools(List.of()).searchDuplicateCandidates("Error Description: Failed with NPE", "PROJ");

            assertThat(candidates).containsExactly(
                    new JiraIssue(10001L, "BUG-1", "Similar NPE in login flow", "Similar NPE", "Bug", "Open", "PROJ", null, null));
            assertThat(queryCaptor.getValue()).isEqualTo(new VectorQuery("jira_issues", List.of("Error Description: Failed with NPE"),
                    new VectorFilter(
                            List.of(new FieldCondition("issueType", new MatchValue("Bug")),
                                    new FieldCondition("projectKey", new MatchValue("PROJ"))),
                            List.of(new FieldCondition("status", new MatchAny(TERMINAL_STATUSES)))),
                    5, 0.75, true));
        }

        @Test
        void searchDuplicateCandidates_shouldExcludeNoStatus_whenNoTerminalStatusIsConfigured() {
            when(config.getTerminalStatuses()).thenReturn(List.of());
            when(vectorSearch.search(queryCaptor.capture())).thenReturn(List.of());

            tools(List.of()).searchDuplicateCandidates("NPE", "PROJ");

            assertThat(queryCaptor.getValue().filter()).isNotNull();
            assertThat(queryCaptor.getValue().filter().mustNot()).isEmpty();
        }

        @Test
        void searchDuplicateCandidates_shouldSkipPayloadsThatAreEmptyOrNoIssue() throws IOException {
            when(vectorSearch.search(any())).thenReturn(List.of(
                    hit("{}"),
                    hit("""
                            {"key": "BUG-2", "summary": "no id"}"""),
                    hit("""
                            {"id": 3, "key": "BUG-3", "summary": "s", "description": "d", "issueType": "Bug", "status": ""}""")));
            var tools = tools(List.of());
            var candidates = new ArrayList<JiraIssue>();

            var logged = loggedMessagesOf(IncidentTools.class, () -> candidates.addAll(tools.searchDuplicateCandidates("NPE", "PROJ")));

            assertThat(candidates).extracting(JiraIssue::key).containsExactly("BUG-3");
            assertThat(logged)
                    .contains("Found 1 potential duplicates via RAG.")
                    .anyMatch(line -> line.startsWith("Failed to parse JiraIssue from payload:"));
        }

        @ParameterizedTest
        @CsvSource(value = {"''", "'   '"})
        void searchDuplicateCandidates_shouldEndTheRunWithoutSearching_whenTheProjectKeyIsBlank(String projectKey) {
            var tools = tools(List.of());

            assertThatThrownBy(() -> tools.searchDuplicateCandidates("NPE", projectKey))
                    .isInstanceOfSatisfying(ToolExecutionException.class, IncidentToolsTest::assertEndsTheRun)
                    .hasMessage("projectKey must not be blank for duplicate detection.");
            verifyNoInteractions(vectorSearch);
        }

        @Test
        void searchDuplicateCandidates_shouldEndTheRun_whenTheSearchFails() {
            when(vectorSearch.search(any())).thenThrow(new IllegalStateException("The collection 'jira_issues' has no dense vector"));
            var tools = tools(List.of());

            assertThatThrownBy(() -> tools.searchDuplicateCandidates("NPE", "PROJ"))
                    .isInstanceOfSatisfying(ToolExecutionException.class, IncidentToolsTest::assertEndsTheRun)
                    .hasMessageContaining("PROJ")
                    .hasMessageContaining("has no dense vector");
        }
    }

    @Nested
    class CheckAllDuplicates {

        @Test
        void checkAllDuplicates_shouldAnswerWithoutTheSubAgent_whenNeitherLinkedNorFoundCandidatesExist() {
            when(testManagement.fetchLinkedIssueIds("PROJ-T1")).thenReturn(List.of());

            assertThat(tools(List.of()).checkAllDuplicates())
                    .isEqualTo(new DuplicateDetectionResult(List.of(), "No duplicate candidates were provided."));
            verifyNoInteractions(duplicateDetector, jira);
        }

        @Test
        void checkAllDuplicates_shouldCheckTheOpenLinkedBugsAndTheFoundIssuesOnceEachInOneSubAgentRun() throws IOException {
            when(testManagement.fetchLinkedIssueIds("PROJ-T1")).thenReturn(List.of(10001L, 10002L, 10004L, 10005L));
            when(jira.searchIssues(LINKED_ISSUES_JQL, JiraIssue.REST_FIELDS)).thenReturn(List.of(
                    restIssue("10001", "BUG-1", "Linked open bug", "Bug", "Open"), restIssue("10002", "bug-2", "Linked bug", "Bug", "In Progress"),
                    restIssue("10004", "BUG-4", "Linked closed bug", "Bug", "Closed"),
                    restIssue("10005", "STORY-5", "Linked story", "Story", "Open")));
            when(vectorSearch.search(any())).thenReturn(List.of(hit("""
                    {"id": 10003, "key": "BUG-3", "summary": "S3", "description": "D3", "issueType": "Bug"}"""),
                    hit("""
                            {"id": 10001, "key": "bug-1", "summary": "Found twin", "description": "Twin", "issueType": "Bug"}""")));
            var expected = new DuplicateDetectionResult(List.of(new DuplicateIssue("10001", "BUG-1", "Same issue"),
                    new DuplicateIssue("10003", "BUG-3", "Same failure")), "Found 2 duplicates out of 3 unique candidates.");
            runningTheDetectorAnswers(new OperationExecutionResult<>(SUCCESS, "ok", expected));
            var tools = tools(List.of());
            tools.searchDuplicateCandidates("NPE", "PROJ");
            var results = new ArrayList<DuplicateDetectionResult>();

            var logged = loggedMessagesOf(IncidentTools.class, () -> results.add(tools.checkAllDuplicates()));

            assertThat(results).containsExactly(expected);
            verify(duplicateDetector).detectDuplicates(detectorInputCaptor.capture());
            var detectorInput = ((TextContent) detectorInputCaptor.getValue().getFirst()).text();
            assertThat(detectorInput).startsWith("## New incident\n" + INCIDENT.strip())
                    .contains("## Already reported incidents", "\"key\":\"BUG-1\"", "\"key\":\"bug-2\"", "Linked open bug", "Linked bug",
                            "{\"issueId\":\"10003\",\"key\":\"BUG-3\",\"content\":\"S3\\n\\nD3\"}")
                    .doesNotContain("BUG-4", "STORY-5", "Found twin");
            assertThat(logged).contains("2 of the 4 issue(s) linked to test case PROJ-T1 are open bugs.",
                            "Removed 1 candidate(s) because they are the instances of the same issue.",
                            "Starting duplicate check for 3 candidate(s)...")
                    .anyMatch(line -> line.matches("Duplicate check for 3 candidate\\(s\\) completed in \\d+\\.\\d{3}s"));
        }

        @Test
        void checkAllDuplicates_shouldCheckOnlyTheFoundIssues_whenTheRequestNamesNoTestCase() throws IOException {
            when(vectorSearch.search(any())).thenReturn(List.of(hit("""
                    {"id": 10003, "key": "BUG-3", "summary": "S3", "description": "D3", "issueType": "Bug"}""")));
            runningTheDetectorAnswers(new OperationExecutionResult<>(SUCCESS, "ok", new DuplicateDetectionResult(List.of(), "None.")));
            var tools = new IncidentTools(config, () -> testManagement, () -> vectorSearch, jira, duplicateDetector,
                    new TaskRequest("task-1", "The login test failed with an NPE.", List.of(), List.of()));
            tools.searchDuplicateCandidates("NPE", "PROJ");

            assertThat(tools.checkAllDuplicates().message()).isEqualTo("None.");
            verifyNoInteractions(testManagement, jira);
        }

        @Test
        void checkAllDuplicates_shouldEndTheRun_whenTheLinkedIssuesCannotBeRead() {
            when(testManagement.fetchLinkedIssueIds("PROJ-T1")).thenThrow(new IllegalStateException("Zephyr answered 500"));
            var tools = tools(List.of());

            assertThatThrownBy(tools::checkAllDuplicates)
                    .isInstanceOfSatisfying(ToolExecutionException.class, IncidentToolsTest::assertEndsTheRun)
                    .hasMessageContaining("PROJ-T1")
                    .hasMessageContaining("Zephyr answered 500");
            verifyNoInteractions(duplicateDetector);
        }

        @Test
        void checkAllDuplicates_shouldReadEachLinkedIssueAlone_andSkipTheOneJiraCannotRead_whenJiraRefusesTheWholeSearch() {
            when(testManagement.fetchLinkedIssueIds("PROJ-T1")).thenReturn(List.of(10001L, 10006L));
            var wholeSearchRefusal = refusal("An issue with key '10006' does not exist for field 'issue'.");
            var singleSearchRefusal = refusal("Issue 10006 does not exist or you do not have permission to see it.");
            when(jira.searchIssues("issue in (10001, 10006)", JiraIssue.REST_FIELDS)).thenThrow(wholeSearchRefusal);
            when(jira.searchIssues("issue in (10001)", JiraIssue.REST_FIELDS))
                    .thenReturn(List.of(restIssue("10001", "BUG-1", "Linked open bug", "Bug", "Open")));
            when(jira.searchIssues("issue in (10006)", JiraIssue.REST_FIELDS)).thenThrow(singleSearchRefusal);
            runningTheDetectorAnswers(new OperationExecutionResult<>(SUCCESS, "ok", new DuplicateDetectionResult(List.of(), "None.")));
            var tools = tools(List.of());

            var logged = loggedMessagesOf(IncidentTools.class, () -> assertThat(tools.checkAllDuplicates().message()).isEqualTo("None."));

            verify(duplicateDetector).detectDuplicates(detectorInputCaptor.capture());
            assertThat(((TextContent) detectorInputCaptor.getValue().getFirst()).text()).contains("\"key\":\"BUG-1\"", "Linked open bug");
            assertThat(logged).contains(
                    "Jira refused to read the 2 linked issues at once, so each is read on its own: "
                            + "An issue with key '10006' does not exist for field 'issue'.",
                    "The linked issue 10006 is not checked for duplicates, because Jira cannot read it: "
                            + "Issue 10006 does not exist or you do not have permission to see it.",
                    "1 of the 2 issue(s) linked to test case PROJ-T1 are open bugs.");
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 503})
        void checkAllDuplicates_shouldEndTheRun_whenJiraFailsOtherwiseThanByRefusingTheSearch(int status) {
            when(testManagement.fetchLinkedIssueIds("PROJ-T1")).thenReturn(List.of(10001L, 10006L));
            var failure = mock(HttpCallException.class);
            when(failure.statusCode()).thenReturn(OptionalInt.of(status));
            when(failure.getMessage()).thenReturn("Jira answered %d".formatted(status));
            when(jira.searchIssues("issue in (10001, 10006)", JiraIssue.REST_FIELDS)).thenThrow(failure);
            var tools = tools(List.of());

            assertThatThrownBy(tools::checkAllDuplicates)
                    .isInstanceOfSatisfying(ToolExecutionException.class, IncidentToolsTest::assertEndsTheRun)
                    .hasMessageContaining("PROJ-T1")
                    .hasMessageContaining("Jira answered %d".formatted(status));
            verify(jira).searchIssues(anyString(), anyList());
            verifyNoInteractions(duplicateDetector);
        }

        @Test
        void checkAllDuplicates_shouldDropEveryDuplicateTheJudgeNamesThatIsNoCandidate() {
            var judged = new DuplicateDetectionResult(List.of(new DuplicateIssue("10001", "bug-1", "Same issue"),
                    new DuplicateIssue("10009", "BUG-9", "Invented")), "Found 2 duplicates.");
            runningTheDetectorAnswers(new OperationExecutionResult<>(SUCCESS, "ok", judged));
            linkingOneOpenBug();
            var tools = tools(List.of());
            var results = new ArrayList<DuplicateDetectionResult>();

            var logged = loggedMessagesOf(IncidentTools.class, () -> results.add(tools.checkAllDuplicates()));

            assertThat(results).containsExactly(new DuplicateDetectionResult(List.of(new DuplicateIssue("10001", "bug-1", "Same issue")),
                    "Found 2 duplicates."));
            assertThat(logged).contains("The duplicate judge named BUG-9, which is no candidate of the new incident; ignoring it.");
        }

        @Test
        void checkAllDuplicates_shouldHandTheFailureToTheModel_whenTheSubAgentFails() {
            runningTheDetectorAnswers(new OperationExecutionResult<>(ERROR, "The model is overloaded", null));
            linkingOneOpenBug();
            var tools = tools(List.of());

            assertThatThrownBy(tools::checkAllDuplicates)
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessageContaining("The model is overloaded");
        }

        @Test
        void checkAllDuplicates_shouldHandTheInterruptionOfTheSubAgentToTheModel() {
            when(duplicateDetector.executeAndGetResult(any())).thenThrow(new AgentInterruptedException("the candidates are empty"));
            linkingOneOpenBug();
            var tools = tools(List.of());

            assertThatThrownBy(tools::checkAllDuplicates)
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessageContaining("the candidates are empty");
        }

        private void linkingOneOpenBug() {
            when(testManagement.fetchLinkedIssueIds("PROJ-T1")).thenReturn(List.of(10001L));
            when(jira.searchIssues("issue in (10001)", JiraIssue.REST_FIELDS))
                    .thenReturn(List.of(restIssue("10001", "BUG-1", "Linked open bug", "Bug", "Open")));
        }

        private static HttpCallException refusal(String message) {
            var refusal = mock(HttpCallException.class);
            when(refusal.statusCode()).thenReturn(OptionalInt.of(400));
            when(refusal.getMessage()).thenReturn(message);
            return refusal;
        }

        @SuppressWarnings("unchecked")
        private void runningTheDetectorAnswers(OperationExecutionResult<DuplicateDetectionResult> outcome) {
            when(duplicateDetector.executeAndGetResult(any())).thenAnswer(invocation -> {
                invocation.<Supplier<Result<?>>>getArgument(0).get();
                return outcome;
            });
        }
    }

    @Nested
    class AttachFiles {

        @Test
        void attachFiles_shouldUploadEveryFileOfTheRequestToTheIssue_withAPrefixedNameAndTheMediaTypeOfItsName() {
            var tools = tools(List.of(attachment("screen.png", new byte[]{1, 2, 3}), attachment("log.txt", "trace".getBytes(UTF_8))));

            assertThat(tools.attachFiles("PROJ-1001")).isEqualTo("Attached 2 file(s) to PROJ-1001.");

            var uploaded = uploadedFiles(2);
            assertThat(uploadCaptor.getAllValues()).allSatisfy(upload -> assertThat(upload).hasSize(1));
            assertThat(uploaded).extracting(FileArtifact::content, FileArtifact::mediaType)
                    .containsExactly(tuple(new byte[]{1, 2, 3}, "image/png"), tuple("trace".getBytes(UTF_8), "text/plain"));
            assertThat(uploaded).extracting(FileArtifact::name)
                    .satisfiesExactly(name -> assertThat(name).matches("[0-9a-f]{8}_screen\\.png"),
                            name -> assertThat(name).matches("[0-9a-f]{8}_log\\.txt"));
        }

        @Test
        void attachFiles_shouldAttachEachFileOnce_whenCalledAgain() {
            var tools = tools(List.of(attachment("screen.png", new byte[]{1}), attachment("log.txt", new byte[]{2})));
            tools.attachFiles("PROJ-1001");

            assertThat(tools.attachFiles("PROJ-1001")).isEqualTo("Attached 0 file(s) to PROJ-1001.");

            assertThat(uploadedFiles(2)).extracting(FileArtifact::content).containsExactly(new byte[]{1}, new byte[]{2});
        }

        @Test
        void attachFiles_shouldAttachTheOtherFiles_andNameTheFailedOne_thenUploadOnlyItWhenCalledAgain_whenAnUploadFails() {
            doThrow(new IllegalStateException("Jira answered 413")).doNothing()
                    .when(jira).addAttachments(eq("PROJ-1001"), anyList(), any());
            var tools = tools(List.of(attachment("screen.png", new byte[]{1}), attachment("log.txt", new byte[]{2})));
            var answers = new ArrayList<String>();

            var logged = loggedMessagesOf(IncidentTools.class, () -> answers.add(tools.attachFiles("PROJ-1001")));
            answers.add(tools.attachFiles("PROJ-1001"));

            assertThat(answers.getFirst()).matches("Attached 1 file\\(s\\) to PROJ-1001\\. These files could not be attached, but the "
                    + "issue exists: [0-9a-f]{8}_screen\\.png \\(.*Jira answered 413.*\\)");
            assertThat(answers.getLast()).isEqualTo("Attached 1 file(s) to PROJ-1001.");
            assertThat(uploadedFiles(3)).extracting(FileArtifact::content).containsExactly(new byte[]{1}, new byte[]{2}, new byte[]{1});
            assertThat(logged)
                    .anyMatch(line -> line.matches("Attaching [0-9a-f]{8}_screen\\.png to PROJ-1001 failed: .*Jira answered 413.*"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"../../etc/screen.png", "C:\\runs\\screen.png", "runs/screen.png"})
        void attachFiles_shouldKeepOnlyTheLastSegmentOfAFileName(String fileName) {
            tools(List.of(attachment(fileName, new byte[]{1}))).attachFiles("PROJ-1001");

            verify(jira).addAttachments(eq("PROJ-1001"), uploadCaptor.capture(), any());
            assertThat(uploadCaptor.getValue()).singleElement().extracting(FileArtifact::name).asString()
                    .matches("[0-9a-f]{8}_screen\\.png");
        }

        @Test
        void attachFiles_shouldNameAFileTheSenderGaveNoName_andSendItAsBytes() {
            tools(List.of(attachment(null, new byte[]{1}), attachment(" ", new byte[]{2})))
                    .attachFiles("PROJ-1001");

            assertThat(uploadedFiles(2)).hasSize(2).allSatisfy(file -> {
                assertThat(file.name()).matches("[0-9a-f]{8}_attachment");
                assertThat(file.mediaType()).isEqualTo("application/octet-stream");
            });
        }

        @Test
        void attachFiles_shouldAttachNothing_whenTheRequestHasNoFiles() {
            assertThat(tools(List.of()).attachFiles("PROJ-1001")).isEqualTo("No files to attach.");

            verifyNoInteractions(jira);
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"OTHER-1001", "PROJECT-1001", "PROJ-x", "PROJ-"})
        void attachFiles_shouldSendBackAKeyThatIsNoIssueOfTheProjectOfTheIncident_withoutUploading(String issueKey) {
            var tools = tools(List.of(attachment("log.txt", new byte[]{1})));

            assertThatThrownBy(() -> tools.attachFiles(issueKey)).isInstanceOfSatisfying(ToolExecutionException.class,
                    e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR)).hasMessageContaining("is no issue of project PROJ");
            verifyNoInteractions(jira);
        }

        private List<FileArtifact> uploadedFiles(int uploadCount) {
            verify(jira, times(uploadCount)).addAttachments(eq("PROJ-1001"), uploadCaptor.capture(), any());
            return uploadCaptor.getAllValues().stream().flatMap(List::stream).toList();
        }

        private static Attachment attachment(String fileName, byte[] content) {
            return new Attachment(fileName, Base64.getEncoder().encodeToString(content));
        }
    }

    @Nested
    class LinkIssueToTestCase {

        @Test
        void linkIssueToTestCase_shouldLinkTheIssueInTheTestManagementSystemAndConfirmIt() {
            assertThat(tools(List.of()).linkIssueToTestCase("TC-123", 10001, "Relates"))
                    .isEqualTo("Successfully linked issue 10001 to test case TC-123 with type Relates");
            verify(testManagement).linkIssueToTestCase("TC-123", 10001, "Relates");
        }

        @Test
        void linkIssueToTestCase_shouldEndTheRunSayingThatTheIssueExistsAndTheLinkMayExist_whenLinkingFails() {
            doThrow(new IllegalStateException("Zephyr did not answer within 30 s")).when(testManagement)
                    .linkIssueToTestCase("TC-123", 10001, "Relates");
            var tools = tools(List.of());

            assertThatThrownBy(() -> tools.linkIssueToTestCase("TC-123", 10001, "Relates"))
                    .isInstanceOfSatisfying(ToolExecutionException.class, IncidentToolsTest::assertEndsTheRun)
                    .hasMessageContaining("Zephyr did not answer within 30 s")
                    .hasMessageContaining("issue 10001")
                    .hasMessageContaining("the issue exists, and the link may exist too");
        }
    }

    private static void assertEndsTheRun(ToolExecutionException exception) {
        assertThat(exception.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR);
    }

    private IncidentTools tools(List<Attachment> attachments) {
        var request = new TaskRequest("task-1", INCIDENT, List.of(), attachments);
        return new IncidentTools(config, () -> testManagement, () -> vectorSearch, jira, duplicateDetector, request);
    }

    private static JsonNode restIssue(String id, String key, String summary, String type, String status) {
        return JSON.valueToTree(Map.of("id", id, "key", key, "fields", Map.of("summary", summary, "description", "",
                "issuetype", Map.of("name", type), "status", Map.of("name", status))));
    }

    private static ScoredPoint hit(String payload) throws IOException {
        JsonNode node = JSON.readTree(payload);
        return new ScoredPoint("point-1", 0.85, node);
    }
}
