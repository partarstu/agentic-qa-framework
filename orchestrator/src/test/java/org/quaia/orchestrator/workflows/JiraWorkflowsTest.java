// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import io.avaje.inject.BeanScope;
import io.javalin.http.Context;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.quaia.core.AgentConfig;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.utils.AdditionalFieldsInstruction;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.agents.TaskDispatcher.TaskTimeout;
import org.quaia.orchestrator.dashboard.DashboardAuth;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.workflows.TestCaseIndexUpdate.IndexUpdate.NotUpdated;
import org.quaia.orchestrator.workflows.TestCaseIndexUpdate.IndexUpdate.SyncStillRunning;
import org.quaia.orchestrator.workflows.TestCaseIndexUpdate.IndexUpdate.Updated;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static io.javalin.http.HttpStatus.UNPROCESSABLE_CONTENT;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_AGENT;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;
import static org.quaia.orchestrator.TestOrchestratorServers.serving;

class JiraWorkflowsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API_KEY = "workflow-key";
    private static final String REVIEW = "/new-requirements-available";
    private static final String DESIGN = "/story-ready-for-test-case-generation";
    private static final String STORY = "{\"issueKey\": \"PROJ-42\"}";
    private static final String DESIGN_TASK = "Design test cases for Jira user story PROJ-42";
    private static final TaskDispatcher DISPATCHER = mock(TaskDispatcher.class);
    private static final TestCaseIndexUpdate INDEX_UPDATE = mock(TestCaseIndexUpdate.class);
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static BeanScope scope;
    private static OrchestratorConfig config;
    private static int port;

    @BeforeAll
    static void startServer() {
        port = freePort();
        config = startableWith(Map.of("PORT", String.valueOf(port), "ORCHESTRATOR_API_KEY", API_KEY,
                "JIRA_ADDITIONAL_FIELD_IDS", "customfield_10001", "TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS", "1234",
                "AGENT_DISCOVERY_PORTS", ""));
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), any(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                .bean(ModelFactory.class, modelFactory).bean(TaskDispatcher.class, DISPATCHER).bean(TestCaseIndexUpdate.class, INDEX_UPDATE)
                .build();
        scope.get(OrchestratorServer.class).start();
    }

    @AfterAll
    static void stopServer() {
        scope.close();
    }

    @BeforeEach
    void updateTheIndex() {
        when(INDEX_UPDATE.update(anyString())).thenReturn(new Updated());
    }

    @AfterEach
    void forgetStubs() {
        reset(DISPATCHER, INDEX_UPDATE);
    }

    @Test
    void review_shouldSendTheStoryWithTheAdditionalFieldsInstruction_andAnswerItsCompletion() throws Exception {
        when(DISPATCHER.sendText(anyString(), anyString(), isNull())).thenReturn(task(TASK_STATE_COMPLETED, List.of()));
        var responses = new ArrayList<HttpResponse<String>>();

        var logged = loggedMessagesOf(JiraWorkflows.class, () -> responses.add(post(port, REVIEW, STORY)));

        assertThat(responses.getFirst().statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(responses.getFirst().body()))
                .isEqualTo(JSON.readTree("{\"message\": \"Review of the requirements for Jira user story PROJ-42 completed.\"}"));
        var instruction = AdditionalFieldsInstruction.render(config).orElseThrow();
        assertThat(instruction).contains("customfield_10001");
        verify(DISPATCHER)
                .sendText("Jira user story with key PROJ-42\n\n%s".formatted(instruction), "Review the Jira user story PROJ-42", null);
        assertThat(logged).containsExactly("Received an event from Jira, requesting requirements review from an agent.",
                "Received response from an agent, requirements review seems to be complete.");
    }

    @Test
    void review_shouldSendTheStoryAlone_whenNoAdditionalFieldIsConfigured() throws Exception {
        var otherPort = freePort();
        var withoutFields = startableWith(Map.of("PORT", String.valueOf(otherPort), "ORCHESTRATOR_API_KEY", API_KEY,
                "JIRA_ADDITIONAL_FIELD_IDS", ""));
        var server = serving(withoutFields, mock(DashboardAuth.class), new JiraWorkflows(DISPATCHER, scope.get(TaskArtifacts.class),
                scope.get(ErrorRecorder.class), withoutFields, INDEX_UPDATE));
        server.start();
        try {
            when(DISPATCHER.sendText(anyString(), anyString(), isNull())).thenReturn(task(TASK_STATE_COMPLETED, List.of()));

            assertThat(post(otherPort, REVIEW, STORY).statusCode()).isEqualTo(200);

            verify(DISPATCHER).sendText("Jira user story with key PROJ-42", "Review the Jira user story PROJ-42", null);
        } finally {
            server.close();
        }
    }

    @Test
    void review_shouldAnswer500AndRecordIt_whenTheAgentDidNotComplete() throws Exception {
        when(DISPATCHER.sendText(anyString(), anyString(), isNull()))
                .thenReturn(new DispatchedTask("task-1", "agent-1", mock(AgentCard.class), "remote-1", failedStatus("Story not found"),
                        List.of()));

        var response = post(port, REVIEW, STORY);

        var detail = "Task for Review of the user story PROJ-42 has an unexpected status 'TASK_STATE_FAILED'. Root cause: Story not found";
        assertDetail(response, 500, detail);
        assertThat(recordedErrors()).contains(detail);
    }

    @Test
    void review_shouldAnswer500WithTheFailureAndRecordIt_whenTheWorkflowFails() throws Exception {
        when(DISPATCHER.sendText(anyString(), anyString(), isNull())).thenThrow(new IllegalStateException("refused"));

        var response = post(port, REVIEW, STORY);

        assertDetail(response, 500, "Requirements review failed: refused");
        assertThat(recordedErrors()).contains("Requirements review failed: refused");
    }

    @Test
    void review_shouldRecordAnErrorAndAnswer500_whenTheWorkflowEndsWithOne() throws Exception {
        when(DISPATCHER.sendText(anyString(), anyString(), isNull())).thenThrow(new StackOverflowError("deep"));

        var response = post(port, REVIEW, STORY);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(recordedErrors()).contains("Requirements review failed: deep");
    }

    @Test
    void review_shouldAnswerAFailureWithItsOwnStatus() throws Exception {
        when(DISPATCHER.sendText(anyString(), anyString(), isNull()))
                .thenThrow(new HttpFailure(SERVICE_UNAVAILABLE, "No suitable agent became available."));

        var response = post(port, REVIEW, STORY);

        assertDetail(response, 503, "No suitable agent became available.");
    }

    @Test
    void design_shouldUpdateTheIndexThenSendTheStoryKeyAsTheDesignRequest_withTheDesignTimeout_andAnswerAndLogTheResult()
            throws Exception {
        var result = """
                {"testCaseKeys": ["PROJ-T1"], "iterations": 2, "stopReason": "converged", "changes": [
                {"testCaseName": "A", "change": "merged", "finding": "f1"},
                {"testCaseName": "A", "change": "restored", "finding": "f2"},
                {"testCaseName": "B", "change": "deleted", "finding": "f3"},
                {"testCaseName": "C", "change": "deleted", "finding": "f4"}]}""";
        when(DISPATCHER.send(any(), anyString(), isNull(), any())).thenReturn(task(TASK_STATE_COMPLETED, List.of(textArtifact(result))));
        var responses = new ArrayList<HttpResponse<String>>();

        var logged = loggedMessagesOf(JiraWorkflows.class, () -> responses.add(post(port, DESIGN, STORY)));

        assertThat(responses.getFirst().statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(responses.getFirst().body())).isEqualTo(JSON.readTree("""
                {"message": "Test case design for Jira user story PROJ-42 completed.", "testCaseKeys": ["PROJ-T1"],
                "reviewIterations": 2, "stopReason": "converged"}"""));
        var message = ArgumentCaptor.forClass(Message.class);
        var order = inOrder(INDEX_UPDATE, DISPATCHER);
        order.verify(INDEX_UPDATE).update("PROJ");
        order.verify(DISPATCHER).send(message.capture(), eq(DESIGN_TASK), isNull(), eq(new TaskTimeout(Duration.ofSeconds(1234),
                "Test case design for Jira user story PROJ-42 did not finish within 1234 seconds and was cancelled.")));
        assertThat(message.getValue().role()).isEqualTo(ROLE_USER);
        assertThat(message.getValue().parts()).satisfiesExactly(
                text -> assertThat(text).isEqualTo(new TextPart(DESIGN_TASK)),
                data -> assertThat(((DataPart) data).data())
                        .isEqualTo(Map.of("storyKey", "PROJ-42", "existingTestCasesNotUpdated", false)));
        assertThat(logged).containsExactly("Received an event from Jira, requesting the test case design from an agent.",
                "Test case design for PROJ-42 saved 1 test case(s) [PROJ-T1] after 2 review iteration(s), stop reason: converged; "
                        + "deleted 2, merged 1, restored 1 test case(s).");
    }

    @Test
    void design_shouldTellTheAgentTheIndexWasNotUpdated_andLogAWarning_whenTheIndexUpdateFails() throws Exception {
        when(INDEX_UPDATE.update("MY_APP2")).thenReturn(new NotUpdated("The sync ended as failed: Zephyr refused."));
        when(DISPATCHER.send(any(), anyString(), isNull(), any())).thenReturn(completedDesign("[]"));
        var responses = new ArrayList<HttpResponse<String>>();

        var logged = loggedMessagesOf(JiraWorkflows.class, () -> responses.add(post(port, DESIGN, "{\"issueKey\": \"MY_APP2-7\"}")));

        assertThat(responses.getFirst().statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(responses.getFirst().body()).path("testCaseKeys").isArray()).isTrue();
        var message = ArgumentCaptor.forClass(Message.class);
        verify(DISPATCHER).send(message.capture(), anyString(), isNull(), any());
        assertThat(((DataPart) message.getValue().parts().getLast()).data())
                .isEqualTo(Map.of("storyKey", "MY_APP2-7", "existingTestCasesNotUpdated", true));
        assertThat(logged).contains("The test case index of project MY_APP2 could not be updated before the design of MY_APP2-7: "
                + "The sync ended as failed: Zephyr refused.");
    }

    @Test
    void design_shouldAnswer503AndRecordIt_withoutATask_whenAnotherSyncOfTheProjectStillRuns() throws Exception {
        when(INDEX_UPDATE.update("PROJ")).thenReturn(new SyncStillRunning());

        var response = post(port, DESIGN, STORY);

        var detail = "Test case design failed for user story PROJ-42: a sync of the test cases of project PROJ has been running for "
                + "more than 5 minutes; send the story again later.";
        assertDetail(response, 503, detail);
        assertThat(recordedErrors()).contains(detail);
        verifyNoInteractions(DISPATCHER);
    }

    @Test
    void design_shouldAnswer500WithTheAgentsReason_andRecordItWithTheTaskAndTheAgent_whenTheTaskFailed() throws Exception {
        when(DISPATCHER.send(any(), anyString(), isNull(), any())).thenReturn(new DispatchedTask("task-7", "agent-3",
                mock(AgentCard.class), "remote-1", failedStatus("the user story could not be read: 404 Not Found"), List.of()));

        var response = post(port, DESIGN, STORY);

        var detail = "Test case design failed for user story PROJ-42: the user story could not be read: 404 Not Found";
        assertDetail(response, 500, detail);
        assertThat(scope.get(ErrorHistory.class).all()).anySatisfy(error -> {
            assertThat(error.message()).isEqualTo(detail);
            assertThat(error.taskId()).isEqualTo("task-7");
            assertThat(error.agentId()).isEqualTo("agent-3");
        });
    }

    @Test
    void design_shouldAnswer409AtOnceAndRecordIt_whileADesignOfTheStoryIsUnderway_andStartANewDesignAfterItEnded() throws Exception {
        var firstUnderway = new CountDownLatch(1);
        var firstMayEnd = new CountDownLatch(1);
        when(INDEX_UPDATE.update("PROJ")).thenAnswer(_ -> {
            firstUnderway.countDown();
            assertThat(firstMayEnd.await(10, SECONDS)).isTrue();
            return new Updated();
        }).thenReturn(new Updated());
        when(DISPATCHER.send(any(), anyString(), isNull(), any())).thenAnswer(_ -> completedDesign("[\"PROJ-T1\"]"));
        try (var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = requests.submit(() -> post(port, DESIGN, STORY));
            assertThat(firstUnderway.await(10, SECONDS)).isTrue();

            var second = post(port, DESIGN, STORY);
            var otherStory = post(port, DESIGN, "{\"issueKey\": \"PROJ-43\"}");

            var detail = "A test case design for Jira user story PROJ-42 is already running.";
            assertDetail(second, 409, detail);
            assertThat(recordedErrors()).contains(detail);
            assertThat(otherStory.statusCode()).isEqualTo(200);
            firstMayEnd.countDown();
            assertThat(first.get(10, SECONDS).statusCode()).isEqualTo(200);
        }

        assertThat(post(port, DESIGN, STORY).statusCode()).isEqualTo(200);
        verify(DISPATCHER, times(3)).send(any(), anyString(), isNull(), any());
    }

    @Test
    void design_shouldAnswer500AndRecordIt_whenTheAgentReturnsAnExecutionError() throws Exception {
        var error = "{\"errorMessage\": \"Agent execution failed with error: model unavailable\"}";
        when(DISPATCHER.send(any(), anyString(), isNull(), any())).thenReturn(task(TASK_STATE_COMPLETED, List.of(textArtifact(error))));

        var response = post(port, DESIGN, STORY);

        var detail = "Test case design failed for user story PROJ-42: Agent execution failed with error: model unavailable";
        assertDetail(response, 500, detail);
        assertThat(scope.get(ErrorHistory.class).all()).anySatisfy(recorded -> {
            assertThat(recorded.message()).isEqualTo(detail);
            assertThat(recorded.taskId()).isEqualTo("task-1");
            assertThat(recorded.agentId()).isEqualTo("agent-1");
        });
    }

    @Test
    void design_shouldAnswer500WithTheFailureAndRecordIt_whenTheWorkflowFails() throws Exception {
        when(DISPATCHER.send(any(), anyString(), isNull(), any())).thenThrow(new IllegalStateException("refused"));

        var response = post(port, DESIGN, STORY);

        assertDetail(response, 500, "Test case generation workflow failed: refused");
        assertThat(recordedErrors()).contains("Test case generation workflow failed: refused");
    }

    @ParameterizedTest
    @ValueSource(strings = {REVIEW, DESIGN})
    void webhooks_shouldRefuseABodyWithoutAnIssueKeyWith422_beforeAnyAgentRuns(String path) throws Exception {
        var response = post(port, path, "{}");

        assertDetail(response, 422, "Request has no Jira issue key in the payload.");
        verifyNoInteractions(DISPATCHER);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            REVIEW + "|\"proj-1\"|proj-1", REVIEW + "|\"PROJ\"|PROJ", REVIEW + "|\"PROJ-1/../x\"|PROJ-1/../x",
            REVIEW + "|\"../PROJ-1\"|../PROJ-1", DESIGN + "|\"proj-1\"|proj-1", DESIGN + "|\"PROJ-1/../x\"|PROJ-1/../x"})
    void webhooks_shouldRefuseAMalformedIssueKeyWith422_beforeAnyAgentRuns(String path, String issueKey, String quoted) throws Exception {
        var response = post(port, path, "{\"issueKey\": %s}".formatted(issueKey));

        assertDetail(response, 422, "'%s' is not a Jira issue key in the format PROJ-123.".formatted(quoted));
        verifyNoInteractions(DISPATCHER);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {REVIEW + "|not json", DESIGN + "|not json", REVIEW + "|[1]", DESIGN + "|\"text\"",
            REVIEW + "|{\"issueKey\": 42}", DESIGN + "|{\"issueKey\": 42}"})
    void webhooks_shouldRefuseABodyThatIsNoObjectOrHasNoTextKeyWith422_beforeAnyAgentRuns(String path, String body) throws Exception {
        var response = post(port, path, body);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(JSON.readTree(response.body()).path("detail").asText()).isNotEmpty();
        verifyNoInteractions(DISPATCHER);
    }

    private static List<String> recordedErrors() {
        return scope.get(ErrorHistory.class).all().stream().map(ErrorRecord::message).toList();
    }

    private static DispatchedTask task(TaskState state, List<Artifact> artifacts) {
        return new DispatchedTask("task-1", "agent-1", mock(AgentCard.class), "remote-1", new TaskStatus(state), artifacts);
    }

    private static DispatchedTask completedDesign(String testCaseKeys) {
        var result = "{\"testCaseKeys\": %s, \"iterations\": 1, \"stopReason\": \"converged\", \"changes\": []}".formatted(testCaseKeys);
        return task(TASK_STATE_COMPLETED, List.of(textArtifact(result)));
    }

    private static TaskStatus failedStatus(String reason) {
        var message = new Message(ROLE_AGENT, List.of(new TextPart(reason)), "m-1", null, null, null, null, null);
        return new TaskStatus(TASK_STATE_FAILED, message, null);
    }

    private static Artifact textArtifact(String text) {
        return new Artifact("a-1", "result", null, List.of(new TextPart(text)), null, null);
    }

    private static void assertDetail(HttpResponse<String> response, int status, String detail) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(JSON.readTree(response.body())).isEqualTo(JSON.createObjectNode().put("detail", detail));
    }

    private static HttpResponse<String> post(int port, String path, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path)))
                .header("X-API-Key", API_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Nested
    class IssueKeyTests {
        @ParameterizedTest
        @ValueSource(strings = {"{\"issueKey\": \"PROJ-1\"}", "{\"issueKey\": \"MY_PROJ-42\", \"other\": 1}"})
        void issueKeyOf_shouldReadTheIssueKey(String body) throws Exception {
            var key = JiraWorkflows.issueKeyOf(request(body));

            assertThat(key).isEqualTo(JSON.readTree(body).path("issueKey").asText());
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"issueKey\": null}", "{\"issueKey\": \"\"}"})
        void issueKeyOf_shouldRefuseWith422_whenTheIssueKeyIsMissingOrEmpty(String body) {
            assertThatThrownBy(() -> JiraWorkflows.issueKeyOf(request(body)))
                    .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(UNPROCESSABLE_CONTENT))
                    .hasMessage("Request has no Jira issue key in the payload.");
        }

        @ParameterizedTest
        @ValueSource(strings = {"not json", "", "null", "[1]", "\"text\"", "true", "7", "{\"issueKey\": 42}", "{\"issueKey\": true}",
                "{\"issueKey\": [\"PROJ-1\"]}", "{\"issueKey\": {}}"})
        void issueKeyOf_shouldRefuseWith422_whenTheBodyIsNoObjectOrItsIssueKeyNoText(String body) {
            assertThatThrownBy(() -> JiraWorkflows.issueKeyOf(request(body)))
                    .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(UNPROCESSABLE_CONTENT));
        }

        @Test
        void issueKeyOf_shouldQuoteOnlyTheFirst50CharactersOfAMalformedKey() {
            var key = "PROJ-1 ".concat("x".repeat(100));

            assertThatThrownBy(() -> JiraWorkflows.issueKeyOf(request("{\"issueKey\": \"%s\"}".formatted(key))))
                    .hasMessage("'%s' is not a Jira issue key in the format PROJ-123.".formatted(key.substring(0, 50)));
        }

        private static Context request(String body) {
            var context = mock(Context.class);
            when(context.body()).thenReturn(body);
            return context;
        }
    }
}
