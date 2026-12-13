// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskArtifacts.AgentReply;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;

@Timeout(10)
class IncidentRequestsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final IncidentCreationResult INCIDENT = new IncidentCreationResult(null, 12345L, "BUG-123", List.of());
    private static final StepRun STEP = new StepRun("Open the login page", List.of("user"), "The page opens", "It failed", FAILURE, "timeout",
            null, null);

    private final TaskDispatcher dispatcher = mock(TaskDispatcher.class);
    private final TaskArtifacts taskArtifacts = mock(TaskArtifacts.class);
    private final ErrorRecorder errors = mock(ErrorRecorder.class);
    private final IncidentRequests incidents = new IncidentRequests(dispatcher, taskArtifacts, errors,
            new OrchestratorConfig(environment(Map.of("ISSUE_PRIORITY_FIELD_ID", "customfield_10100"))), new BudgetManager(new AgentConfig()));
    private final DispatchedTask task = new DispatchedTask("task-1", "incident-agent", mock(AgentCard.class), "remote-1",
            new TaskStatus(TASK_STATE_COMPLETED), List.of());
    private final List<Artifact> answer = List.of(new Artifact("a-1", "result", null, List.of(new TextPart("{}")), null, null));

    @BeforeEach
    void setUp() {
        when(dispatcher.send(any(), anyString(), isNull(), isNull())).thenReturn(task);
        when(taskArtifacts.artifactsOf(eq(task), anyString())).thenReturn(answer);
        when(taskArtifacts.replyOf(eq(answer), anyString(), eq(IncidentCreationResult.class)))
                .thenReturn(new AgentReply.Result<>(INCIDENT));
    }

    @Test
    void requestFor_shouldSkipTheIncidents_whenNoResultFailed() {
        var results = List.of(result("TC-1", PASSED, "Linux"));

        var logged = loggedMessagesOf(IncidentRequests.class, () -> assertThat(incidents.requestFor(results, "PROJ")).isEqualTo(results));

        assertThat(logged).containsExactly("No failed tests found. Skipping incident creation.");
        verifyNoInteractions(dispatcher);
    }

    @Test
    void requestFor_shouldAttachTheIncidentOfEveryFailedOrErroneousResult_inTheOrderOfTheResults() {
        var results = List.of(result("TC-1", FAILED, "Linux"), result("TC-2", PASSED, "Linux"), result("TC-3", ERROR, "Linux"));

        var logged = loggedMessagesOf(IncidentRequests.class, () -> assertThat(incidents.requestFor(results, "PROJ"))
                .extracting(TestCaseRun::testCaseKey, TestCaseRun::incidentCreationResult)
                .containsExactly(tuple("TC-1", INCIDENT), tuple("TC-2", null),
                        tuple("TC-3", INCIDENT)));

        assertThat(logged).contains("Found 2 failed test(s). Creating incidents in parallel.",
                "Test case TC-1 failed. Initiating incident creation.",
                "Incident creation completed for test case TC-1. Incident key: BUG-123",
                "Incident creation completed for test case TC-3. Incident key: BUG-123");
        verify(dispatcher).send(any(), eq("Create incident report for test case TC-1"), isNull(), isNull());
        verify(taskArtifacts).replyOf(answer, "Incident creation for test case TC-3", IncidentCreationResult.class);
    }

    @Test
    void message_shouldHoldTheInputAsJson_followedByEveryFileOfTheResult() throws Exception {
        var file = new FileArtifact("screen.png", new byte[]{1, 2, 3}, "image/png");
        var failed = new TestCaseRun(List.of(STEP), "TC-1", "Login", FAILED, "Login failed", List.of(file),
                Instant.parse("2026-05-04T10:00:00Z"), Instant.parse("2026-05-04T10:05:00Z"), "Linux", null, testCase("TC-1"), null,
                List.of());
        var message = ArgumentCaptor.forClass(Message.class);

        var logged = loggedMessagesOf(IncidentRequests.class, () -> incidents.requestFor(List.of(failed), "PROJ"));

        verify(dispatcher).send(message.capture(), anyString(), isNull(), isNull());
        var parts = message.getValue().parts();
        assertThat(parts).hasSize(2);
        var input = JSON.readTree(((TextPart) parts.getFirst()).text());
        assertThat(input.fieldNames()).toIterable().containsExactly("projectKey", "testCase", "testExecutionResult",
                "testStepResults", "startTimestamp", "dataRow", "systemDescription", "issuePriorityFieldId");
        assertThat(input.path("projectKey").asText()).isEqualTo("PROJ");
        assertThat(input.path("testCase").path("key").asText()).isEqualTo("TC-1");
        assertThat(input.path("testExecutionResult").asText()).isEqualTo("Login failed");
        assertThat(input.path("testStepResults").get(0).path("stepDescription").asText()).isEqualTo("Open the login page");
        assertThat(input.path("startTimestamp").asText()).isEqualTo("2026-05-04T10:00:00+00:00");
        assertThat(input.path("dataRow")).isEmpty();
        assertThat(input.path("systemDescription").asText()).isEqualTo("Linux");
        assertThat(input.path("issuePriorityFieldId").asText()).isEqualTo("customfield_10100");
        assertThat(parts.getLast()).isInstanceOfSatisfying(FilePart.class, filePart -> {
            var bytes = (FileWithBytes) filePart.file();
            assertThat(bytes.name()).isEqualTo("screen.png");
            assertThat(bytes.mimeType()).isEqualTo("image/png");
            assertThat(Base64.getDecoder().decode(bytes.bytes())).containsExactly(1, 2, 3);
        });
        assertThat(logged).contains("Adding artifact 'screen.png' as file part to incident creation message");
    }

    @Test
    void requestFor_shouldLeaveTheResultWithoutAnIncident_whenTheAgentReportsAnExecutionError() {
        when(taskArtifacts.replyOf(eq(answer), anyString(), eq(IncidentCreationResult.class)))
                .thenReturn(new AgentReply.Failure<>(new AgentExecutionError("API rate limit exceeded")));

        var failed = List.of(result("TC-1", FAILED, "Linux"));
        var logged = loggedMessagesOf(IncidentRequests.class, () -> assertThat(incidents.requestFor(failed, "PROJ")).singleElement()
                .extracting(TestCaseRun::incidentCreationResult).isNull());

        assertThat(logged).contains("Incident creation failed for test case TC-1: API rate limit exceeded",
                "Incident creation completed for test case TC-1. Incident key: N/A");
    }

    @Test
    void requestFor_shouldLogNotAvailable_whenTheIncidentHasNoKey() {
        when(taskArtifacts.replyOf(eq(answer), anyString(), eq(IncidentCreationResult.class)))
                .thenReturn(new AgentReply.Result<>(new IncidentCreationResult(null, null, null, List.of())));

        var logged = loggedMessagesOf(IncidentRequests.class, () -> incidents.requestFor(List.of(result("TC-1", FAILED, "Linux")), "PROJ"));

        assertThat(logged).contains("Incident creation completed for test case TC-1. Incident key: N/A");
    }

    @Test
    void requestFor_shouldRecordTheFailure_andKeepTheResult_whenTheRequestFails() {
        var failure = new IllegalStateException("agent unreachable");
        when(dispatcher.send(any(), anyString(), isNull(), isNull())).thenThrow(failure);
        var failed = result("TC-1", FAILED, "Linux");

        assertThat(incidents.requestFor(List.of(failed), "PROJ")).containsExactly(failed);

        verify(errors).record("Failed to create incident for test case TC-1.", null, null, failure);
    }

    @Test
    void requestFor_shouldFailBeforeAnySend_whenTheResultHasNoSystemDescription() {
        assertThat(incidents.requestFor(List.of(result("TC-1", ERROR, null)), "PROJ")).singleElement()
                .extracting(TestCaseRun::incidentCreationResult).isNull();

        verify(errors).record(eq("Failed to create incident for test case TC-1."), isNull(), isNull(),
                argThat(failure -> failure instanceof NullPointerException && "systemDescription is required".equals(failure.getMessage())));
        verifyNoInteractions(dispatcher);
    }

    @Test
    void requestFor_shouldFailBeforeAnySend_whenTheProjectKeyIsEmpty() {
        incidents.requestFor(List.of(result("TC-1", FAILED, "Linux")), "");

        verify(errors).record(eq("Failed to create incident for test case TC-1."), isNull(), isNull(),
                argThat(failure -> failure instanceof IllegalArgumentException
                        && "projectKey must have at least 1 character".equals(failure.getMessage())));
        verifyNoInteractions(dispatcher);
    }

    @Test
    void requestFor_shouldRecordAndRethrowACancellation_whenAnInterruptedRequestFailsOtherwise() {
        var failure = new IllegalStateException("The call was interrupted");
        doAnswer(_ -> {
            Thread.currentThread().interrupt();
            throw failure;
        }).when(dispatcher).send(any(), anyString(), isNull(), isNull());

        assertThatThrownBy(() -> incidents.requestFor(List.of(result("TC-1", FAILED, "Linux")), "PROJ"))
                .isInstanceOf(CancellationException.class).hasMessage("Incident creation for test case TC-1 was cancelled.")
                .hasCause(failure);
        verify(errors).record(eq("Incident creation for test case TC-1 was cancelled."), isNull(), isNull(),
                any(CancellationException.class));
        verify(errors, never()).record(eq("Failed to create incident for test case TC-1."), any(), any(), any());
    }

    @Test
    void requestFor_shouldRecordAndRethrowACancellation() {
        when(dispatcher.send(any(), anyString(), isNull(), isNull())).thenThrow(new CancellationException("cancelled"));

        assertThatThrownBy(() -> incidents.requestFor(List.of(result("TC-1", FAILED, "Linux")), "PROJ"))
                .isInstanceOf(CancellationException.class);
        verify(errors).record(eq("Incident creation for test case TC-1 was cancelled."), isNull(), isNull(),
                any(CancellationException.class));
    }

    @Test
    void requestFor_shouldCancelEveryRequestAndRecordIt_whenTheCallerIsInterrupted() throws Exception {
        var started = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("The dispatch was cancelled.");
            }
            return task;
        }).when(dispatcher).send(any(), anyString(), isNull(), isNull());
        var failure = new AtomicReference<Throwable>();
        var caller = Thread.ofVirtual().start(() -> {
            try {
                incidents.requestFor(List.of(result("TC-1", FAILED, "Linux")), "PROJ");
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        assertThat(started.await(5, SECONDS)).isTrue();

        caller.interrupt();
        caller.join(5_000);

        assertThat(failure.get()).isInstanceOf(CancellationException.class);
        verify(errors).record(eq("Incident creation for test case TC-1 was cancelled."), isNull(), isNull(),
                any(CancellationException.class));
    }

    @Test
    void requestFor_shouldRethrowAnExceededBudgetAndAnError() {
        doThrow(new BudgetExceededException("budget")).when(dispatcher).send(any(), anyString(), isNull(), isNull());
        assertThatThrownBy(() -> incidents.requestFor(List.of(result("TC-1", FAILED, "Linux")), "PROJ"))
                .isExactlyInstanceOf(BudgetExceededException.class);

        doThrow(new OutOfMemoryError("heap")).when(dispatcher).send(any(), anyString(), isNull(), isNull());
        assertThatThrownBy(() -> incidents.requestFor(List.of(result("TC-1", FAILED, "Linux")), "PROJ"))
                .isExactlyInstanceOf(OutOfMemoryError.class);
        verifyNoInteractions(errors);
    }

    private static TestCaseRun result(String key, TestExecutionStatus status, String systemDescription) {
        return new TestCaseRun(List.of(), key, "Name", status, "boom", List.of(), Instant.parse("2026-05-04T10:00:00Z"), Instant.parse("2026-05-04T10:05:00Z"), systemDescription, null, testCase(key),
                null, List.of());
    }

    private static StoredTestCase testCase(String key) {
        return new StoredTestCase(key, List.of("ui"), "Name", "Sum", "", "", List.of(), "STORY-1", List.of());
    }
}
