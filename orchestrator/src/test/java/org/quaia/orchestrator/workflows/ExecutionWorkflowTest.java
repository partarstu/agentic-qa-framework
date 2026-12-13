// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import io.avaje.inject.BeanScope;
import java.time.Instant;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.TestCaseNotFoundException;
import org.quaia.core.clients.testmanagement.ZephyrClient;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.agents.AgentRouter;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.reporting.TestReporter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.a2a.BoundedTaskExecutor.RESULT_ARTIFACT;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;
import static org.quaia.orchestrator.workflows.SingleTestRunTest.card;

@Timeout(30)
class ExecutionWorkflowTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API_KEY = "workflow-key";
    private static final TaskDispatcher DISPATCHER = mock(TaskDispatcher.class);
    private static final ZephyrClient TEST_MANAGEMENT = mock(ZephyrClient.class);
    private static final TestReporter REPORTER = mock(TestReporter.class);
    private static final AgentRouter ROUTER = mock(AgentRouter.class);
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static BeanScope scope;
    private static int port;
    private String uiAgentId;

    @BeforeAll
    static void startServer() {
        port = freePort();
        var config = startableWith(Map.of("PORT", String.valueOf(port), "ORCHESTRATOR_API_KEY", API_KEY, "AGENT_DISCOVERY_PORTS", "",
                "TEST_ENVIRONMENT_LABEL", "Staging"));
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), any(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                .bean(ModelFactory.class, modelFactory).bean(TaskDispatcher.class, DISPATCHER)
                .bean(TestManagementClient.class, TEST_MANAGEMENT).bean(TestReporter.class, REPORTER).bean(AgentRouter.class, ROUTER)
                .build();
        scope.get(OrchestratorServer.class).start();
    }

    @AfterAll
    static void stopServer() {
        scope.close();
    }

    @BeforeEach
    void registerAgent() {
        uiAgentId = registry().registerOrRefresh("http://ui-host:8001", card("UI agent", "2.5"));
        when(TEST_MANAGEMENT.createTestPlan(anyString(), anyString())).thenReturn(Optional.of("CYCLE-1"));
    }

    @AfterEach
    void forget() {
        reset(DISPATCHER, TEST_MANAGEMENT, REPORTER, ROUTER);
        registry().remove(uiAgentId);
    }

    @Test
    void project_shouldExecuteTheGroupedTestCases_createIncidentsForTheFailedOnes_andUploadAndReportTheResults() throws Exception {
        readyTestCases(testCase("TC-1", "automated", "ui"), testCase("TC-2", "automated"));
        when(ROUTER.selectAll("Execute tests having the following label: ui")).thenReturn(List.of(uiAgentId));
        when(DISPATCHER.send(any(Message.class), eq("Execution of test case TC-1 (type: ui)"), isNull(), isNull()))
                .thenReturn(executionTask(uiAgentId));
        when(DISPATCHER.send(any(Message.class), eq("Create incident report for test case TC-1"), isNull(), isNull()))
                .thenReturn(task("incident-agent", "{\"incidentId\": 7, \"incidentKey\": \"BUG-7\", \"duplicates\": []}"));
        var uploaded = ArgumentCaptor.forClass(List.class);

        var response = new AtomicReference<HttpResponse<String>>();
        var logged = loggedMessagesOf(ExecutionWorkflow.class, () -> response.set(post("/execute-tests", "{\"projectKey\": \"PROJ\"}")));

        assertThat(response.get().statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.get().body())).isEqualTo(JSON.readTree(
                "{\"message\": \"Test execution completed for project PROJ. Ran 1 tests.\", \"reportingFailures\": []}"));
        verify(TEST_MANAGEMENT).createTestExecutions(uploaded.capture(), eq("PROJ"), eq("CYCLE-1"));
        assertThat((List<?>) uploaded.getValue()).singleElement().isInstanceOfSatisfying(TestCaseRun.class, run -> {
            assertThat(run.testCaseKey()).isEqualTo("TC-1");
            assertThat(run.incidentCreationResult()).isNotNull();
            assertThat(run.incidentCreationResult().incidentKey()).isEqualTo("BUG-7");
            assertThat(run.agentInfo()).isNotNull();
            assertThat(run.agentInfo().agentName()).isEqualTo("UI agent");
        });
        verify(REPORTER).generateReport(anyList());
        assertThat(logged).containsSubsequence("Received request to execute automated tests for project 'PROJ'.",
                "Retrieved 2 test cases for automatic execution, grouping them by labels and requesting execution for each group.",
                "Skipping test case TC-2: no recognized test-type label.",
                "Selected agent(s) ['%s'] on host(s) ['exec-host'] for label 'ui'.".formatted(uiAgentId),
                "Collected execution results for 1 test cases.", "Processing failed tests for incident creation.",
                "Generating test execution report based on all execution results.");
    }

    @Test
    void grouping_shouldPutATestCaseIntoTheGroupOfEachOfItsTestTypes() throws Exception {
        readyTestCases(testCase("TC-1", "api", "automated", "ui"));
        when(ROUTER.selectAll(anyString())).thenReturn(List.of());

        var logged = loggedMessagesOf(ExecutionWorkflow.class, () -> post("/execute-tests", "{\"projectKey\": \"PROJ\"}"));

        assertThat(logged).containsSubsequence("No suitable agents found for label 'api'.", "No suitable agents found for label 'ui'.",
                "Skipping execution of test cases for label 'api' as no suitable agents were found.",
                "Skipping execution of test cases for label 'ui' as no suitable agents were found.");
        verify(ROUTER).selectAll("Execute tests having the following label: api");
        verify(ROUTER).selectAll("Execute tests having the following label: ui");
    }

    @Test
    void agentsPerLabel_shouldSkipTheLabel_whenItsSelectionFails() throws Exception {
        readyTestCases(testCase("TC-1", "automated", "ui"));
        when(ROUTER.selectAll(anyString())).thenThrow(new IllegalStateException("model down"));

        var response = new AtomicReference<HttpResponse<String>>();
        var logged = loggedMessagesOf(ExecutionWorkflow.class, () -> response.set(post("/execute-tests", "{\"projectKey\": \"PROJ\"}")));

        assertThat(logged).contains("Failed to select agents for label 'ui': model down");
        assertThat(JSON.readTree(response.get().body()).path("message").asText())
                .isEqualTo("Test execution completed for project PROJ. Ran 0 tests.");
        verifyNoInteractions(REPORTER);
        verify(TEST_MANAGEMENT, never()).createTestPlan(anyString(), anyString());
    }

    @Test
    void agentsPerLabel_shouldSelectNoAgent_whenTheRegistryIsEmpty() {
        registry().remove(uiAgentId);
        readyTestCases(testCase("TC-1", "automated", "ui"));

        var logged = loggedMessagesOf(ExecutionWorkflow.class, () -> post("/execute-tests", "{\"projectKey\": \"PROJ\"}"));

        assertThat(logged).contains("Agent registry is empty. Cannot select any execution agents.");
        verifyNoInteractions(ROUTER);
    }

    @Test
    void project_shouldAnswer500AndRecordTheError_whenTheTestCasesCannotBeFetched() throws Exception {
        when(TEST_MANAGEMENT.readyForExecutionByLabel(anyString(), anyList())).thenThrow(new IllegalStateException("TMS down"));

        var response = post("/execute-tests", "{\"projectKey\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(JSON.readTree(response.body()).path("detail").asText())
                .isEqualTo("Failed to fetch test cases for project PROJ: TMS down");
        assertThat(recordedErrors()).contains("Failed to fetch test cases for project PROJ: TMS down");
    }

    @Test
    void project_shouldAnswerThatNothingRan_whenNoTestCaseIsReady() throws Exception {
        readyTestCases();

        var response = post("/execute-tests", "{\"projectKey\": \"PROJ\"}");

        assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("{\"message\": \"No test cases found to execute.\"}"));
    }

    @Test
    void project_shouldAnswerThatNothingRan_whenNoTestCaseHasATestType() throws Exception {
        readyTestCases(testCase("TC-1", "automated"));

        var response = post("/execute-tests", "{\"projectKey\": \"PROJ\"}");

        assertThat(JSON.readTree(response.body()))
                .isEqualTo(JSON.readTree("{\"message\": \"No test cases with 'automated' label found.\"}"));
        verifyNoInteractions(ROUTER, DISPATCHER);
    }

    @Test
    void project_shouldRefuseARequestWithoutAProjectKey() {
        assertThat(post("/execute-tests", "{}").statusCode()).isEqualTo(422);
        verifyNoInteractions(TEST_MANAGEMENT);
    }

    @Test
    void project_shouldServeOneRunAtATime() throws Exception {
        var firstFetching = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(TEST_MANAGEMENT.readyForExecutionByLabel(anyString(), anyList())).thenAnswer(_ -> {
            firstFetching.countDown();
            release.await(10, SECONDS);
            return new LinkedHashMap<String, List<StoredTestCase>>();
        });
        var workflow = scope.get(ExecutionWorkflow.class);

        var first = Thread.ofVirtual().start(() -> workflow.executeExclusively("PROJ"));
        assertThat(firstFetching.await(10, SECONDS)).isTrue();
        var second = Thread.ofVirtual().start(() -> workflow.executeExclusively("OTHER"));
        while (second.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
        verify(TEST_MANAGEMENT, never()).readyForExecutionByLabel(eq("OTHER"), anyList());

        release.countDown();
        first.join(10_000);
        second.join(10_000);

        verify(TEST_MANAGEMENT).readyForExecutionByLabel("OTHER", List.of("automated"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"HARNESS-T100", "PROJ-42", "PROJ-T٤٢"})
    void manual_shouldAnswerOnlyTheResult_withoutIncidentUploadOrReport(String testCaseKey) throws Exception {
        when(TEST_MANAGEMENT.testCaseByKey(testCaseKey)).thenReturn(testCase(testCaseKey, "ui"));
        when(DISPATCHER.send(any(Message.class), anyString(), eq(uiAgentId), isNull())).thenReturn(executionTask(uiAgentId));

        var response = post("/execute-test", JSON.writeValueAsString(Map.of("testCaseKey", testCaseKey, "agentId", uiAgentId)));

        assertThat(response.statusCode()).isEqualTo(200);
        var body = JSON.readTree(response.body());
        assertThat(body.isArray()).isTrue();
        assertThat(body).hasSize(1);
        assertThat(body.get(0).path("testCaseKey").asText()).isEqualTo(testCaseKey);
        assertThat(body.get(0).path("testExecutionStatus").asText()).isEqualTo("FAILED");
        assertThat(body.get(0).path("agentInfo").path("agentName").asText()).isEqualTo("UI agent");
        verify(DISPATCHER).send(any(Message.class), eq("Execution of test case %s (type: manual)".formatted(testCaseKey)), eq(uiAgentId),
                isNull());
        verify(DISPATCHER, times(1)).send(any(), anyString(), any(), any());
        verify(TEST_MANAGEMENT, never()).createTestPlan(anyString(), anyString());
        verify(TEST_MANAGEMENT, never()).createTestExecutions(anyList(), anyString(), anyString());
        verifyNoInteractions(REPORTER);
    }

    @Test
    void manual_shouldAnswer404AndRecordTheError_forAnUnknownTestCase() throws Exception {
        var notFound = mock(TestCaseNotFoundException.class);
        when(notFound.getMessage()).thenReturn("Test case HARNESS-T404 was not found.");
        when(TEST_MANAGEMENT.testCaseByKey("HARNESS-T404")).thenThrow(notFound);

        var response = post("/execute-test", "{\"testCaseKey\": \"HARNESS-T404\", \"agentId\": \"agent-1\"}");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(JSON.readTree(response.body()).path("detail").asText()).isEqualTo("Test case HARNESS-T404 was not found.");
        assertThat(recordedErrors()).contains("Test case HARNESS-T404 was not found.");
        verifyNoInteractions(DISPATCHER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"smoke-t1", "HARNESS-X1", "HARNESS-T", "HARNESS", "", "HARNESS-1\n"})
    void manual_shouldRefuseAMalformedTestCaseKey(String testCaseKey) throws Exception {
        var response = post("/execute-test", JSON.writeValueAsString(Map.of("testCaseKey", testCaseKey, "agentId", "agent-1")));

        assertThat(response.statusCode()).isEqualTo(422);
        verifyNoInteractions(TEST_MANAGEMENT);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101})
    void manual_shouldRefuseAnAgentIdOutsideItsLength(int length) throws Exception {
        var response = post("/execute-test", JSON.writeValueAsString(Map.of("testCaseKey", "PROJ-1", "agentId", "a".repeat(length))));

        assertThat(response.statusCode()).isEqualTo(422);
    }

    @Test
    void manual_shouldRefuseATestCaseKeyOfMoreThan100Characters() throws Exception {
        var key = "P-%s".formatted("1".repeat(99));

        var response = post("/execute-test", JSON.writeValueAsString(Map.of("testCaseKey", key, "agentId", "agent-1")));

        assertThat(response.statusCode()).isEqualTo(422);
    }

    private static AgentRegistry registry() {
        return scope.get(AgentRegistry.class);
    }

    private static void readyTestCases(StoredTestCase... testCases) {
        var byLabel = new LinkedHashMap<String, List<StoredTestCase>>();
        if (testCases.length > 0) {
            byLabel.put("automated", List.of(testCases));
        }
        when(TEST_MANAGEMENT.readyForExecutionByLabel("PROJ", List.of("automated"))).thenReturn(byLabel);
    }

    private static StoredTestCase testCase(String key, String... labels) {
        return new StoredTestCase(key, List.of(labels), "Name of %s".formatted(key), "Sum", "", "", List.of(), "STORY-1", List.of());
    }

    private static TestCaseRun failedRun() {
        return new TestCaseRun(List.of(), "TC-1", "Name of TC-1", FAILED, "Login failed", List.of(), Instant.parse("2026-05-04T10:00:00Z"), Instant.parse("2026-05-04T10:05:00Z"), "Linux", null, null, null, List.of());
    }

    private static DispatchedTask executionTask(String agentId) {
        return new DispatchedTask("task-1", agentId, mock(AgentCard.class), "remote-1", new TaskStatus(TASK_STATE_COMPLETED),
                List.of(new Artifact("a-1", RESULT_ARTIFACT, null, List.of(new TextPart(JsonMappers.toJson(failedRun()))), null, null)));
    }

    private static DispatchedTask task(String agentId, String text) {
        return new DispatchedTask("task-1", agentId, mock(AgentCard.class), "remote-1", new TaskStatus(TASK_STATE_COMPLETED),
                List.of(new Artifact("a-1", "result", null, List.of(new TextPart(text)), null, null)));
    }

    private static List<String> recordedErrors() {
        return scope.get(ErrorHistory.class).all().stream().map(ErrorRecord::message).toList();
    }

    private static HttpResponse<String> post(String path, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:%d%s".formatted(port, path)))
                .header("X-API-Key", API_KEY).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
