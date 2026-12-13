// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.AgentInfo;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskArtifacts.AgentReply;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Instant;
import java.time.InstantSource;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;

import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;

class SingleTestRunTest {
    private static final Instant NOW = Instant.parse("2026-11-17T13:05:02.123456Z");
    private static final TestStep STEP = new TestStep("Log in", List.of("user"), "Logged in");
    private static final StoredTestCase TEST_CASE = new StoredTestCase("TC-1", List.of("ui"), "Login works", "Sum", "",
            "The app is open\n\n  A user exists ", List.of(STEP), "STORY-1", List.of());
    private static final String DESCRIPTION = "Execution of test case TC-1 (type: ui)";

    private final TaskDispatcher dispatcher = mock(TaskDispatcher.class);
    private final TaskArtifacts taskArtifacts = mock(TaskArtifacts.class);
    private final AgentRegistry registry = mock(AgentRegistry.class);
    private final ErrorRecorder errors = mock(ErrorRecorder.class);
    private final SingleTestRun run = new SingleTestRun(dispatcher, taskArtifacts, registry, errors,
            new OrchestratorConfig(environment(Map.of("TEST_ENVIRONMENT_LABEL", "Staging"))), InstantSource.fixed(NOW));
    private final Artifact result = new Artifact("a-1", "agentExecutionResult", null, List.of(new TextPart("{}")), null, null);
    private final Artifact logs = new Artifact("a-2", "logs", null,
            List.of(new FilePart(new FileWithBytes("text/plain", "run.log", Base64.getEncoder().encodeToString("line".getBytes(UTF_8))))),
            null, null);
    private final Artifact step = new Artifact("a-3", "testStepResult", null, List.of(new TextPart("{\"step\": 1}")), null, null);
    private final List<Artifact> artifacts = List.of(step, result, logs);

    @BeforeEach
    void setUp() {
        when(registry.cardOf("agent-2")).thenReturn(Optional.of(card("Routed agent", "2.5")));
        when(registry.nameOf("agent-2")).thenReturn("Routed agent");
        when(dispatcher.send(any(Message.class), anyString(), any(), isNull())).thenReturn(dispatched("agent-2"));
        when(taskArtifacts.artifactsOf(any(), anyString())).thenReturn(artifacts);
        when(errors.fail(any(), anyString(), any(), any(), any())).thenAnswer(
                invocation -> new HttpFailure(invocation.getArgument(0), invocation.getArgument(1)));
    }

    @Test
    void run_shouldSendTheTestCaseAsTheDataPart_andCompleteTheResultTheAgentReported() {
        replyWith(reported(null, null, null));

        var logged = loggedMessagesOf(SingleTestRun.class, () -> assertThat(run.run("agent-1", TEST_CASE, "ui", false))
                .singleElement().satisfies(run -> {
                    assertThat(run.testCaseKey()).isEqualTo("TC-1");
                    assertThat(run.testExecutionStatus()).isEqualTo(PASSED);
                    assertThat(run.startTimestamp()).isEqualTo(NOW);
                    assertThat(run.endTimestamp()).isEqualTo(NOW);
                    assertThat(run.artifacts()).containsExactly(new FileArtifact("run.log", "line".getBytes(UTF_8), "text/plain"));
                    assertThat(run.systemDescription()).isEqualTo("Agent: Routed agent (version 2.5), Environment: Staging");
                    assertThat(run.testCase()).isEqualTo(TEST_CASE);
                    assertThat(run.agentInfo()).isEqualTo(new AgentInfo("Routed agent", "2.5", "Staging"));
                    assertThat(run.dataRow()).isEmpty();
                }));

        assertThat(sentTestCases()).containsExactly(new TestCase("Login works", List.of(new Precondition("The app is open", List.of()),
                new Precondition("A user exists", List.of())), List.of(), List.of(STEP)));
        verify(taskArtifacts).replyOf(List.of(result), DESCRIPTION, TestCaseRun.class);
        assertThat(logged).containsExactly("Executed test case TC-1. Status: passed");
    }

    @Test
    void run_shouldRunTheTestCaseOncePerDataTableRow_withThatRow_inTheOrderOfTheRows() {
        var alice = List.of(new DataEntry("user", "alice"));
        var bob = List.of(new DataEntry("user", "bob"));
        var dataDriven = new StoredTestCase("TC-1", List.of(), "Login works", "", "", null, List.of(STEP), null, List.of(alice, bob));
        replyWith(reported(null, null, null));

        var runs = run.run("agent-1", dataDriven, "ui", false);

        assertThat(runs).extracting(TestCaseRun::dataRow).containsExactly(alice, bob);
        assertThat(sentTestCases()).extracting(TestCase::testData).containsExactly(alice, bob);
    }

    @Test
    void run_shouldKeepTheTimesAndTheSystemTheAgentReported() {
        var start = Instant.parse("2025-01-01T10:00:00Z");
        var end = Instant.parse("2025-01-01T10:01:00Z");
        replyWith(reported(start, end, "Windows 11, Chrome"));

        var completed = run.run("agent-1", TEST_CASE, "ui", false).getFirst();

        assertThat(completed.startTimestamp()).isEqualTo(start);
        assertThat(completed.endTimestamp()).isEqualTo(end);
        assertThat(completed.systemDescription()).isEqualTo("Windows 11, Chrome");
    }

    @Test
    void run_shouldSendTheTaskToThePinnedAgent_whenItIsPinned() {
        replyWith(reported(null, null, null));

        run.run("agent-1", TEST_CASE, "manual", true);

        verify(dispatcher).send(any(Message.class), eq("Execution of test case TC-1 (type: manual)"), eq("agent-1"), isNull());
    }

    @Test
    void agentInfoOf_shouldNameTheRegisteredNameAndAnUnknownVersion_whenTheAgentHasNoCard() {
        when(registry.cardOf("gone")).thenReturn(Optional.empty());
        when(registry.nameOf("gone")).thenReturn("Unknown Agent");

        assertThat(run.agentInfoOf("gone")).isEqualTo(new AgentInfo("Unknown Agent", "unknown", "Staging"));
    }

    @Test
    void run_shouldReturnAnErrorResultNamingTheAgent_whenTheAgentAnsweredWithAnExecutionError() {
        when(taskArtifacts.replyOf(anyList(), anyString(), eq(TestCaseRun.class)))
                .thenReturn(new AgentReply.Failure<>(new AgentExecutionError("The agent broke")));

        assertThat(run.run("agent-1", TEST_CASE, "ui", false)).singleElement().satisfies(run -> {
            assertThat(run.testExecutionStatus()).isEqualTo(ERROR);
            assertThat(run.generalErrorMessage()).isEqualTo("The agent broke");
            assertThat(run.testCaseKey()).isEqualTo("TC-1");
            assertThat(run.testCaseName()).isEqualTo("Login works");
            assertThat(run.stepResults()).isEmpty();
            assertThat(run.systemDescription()).isEqualTo("Agent: Routed agent (version 2.5), Environment: Staging");
            assertThat(run.agentInfo()).isEqualTo(new AgentInfo("Routed agent", "2.5", "Staging"));
            assertThat(run.testCase()).isEqualTo(TEST_CASE);
        });
    }

    @Test
    void run_shouldReturnAnErrorResult_whenTheResultIsUnreadable() {
        when(taskArtifacts.replyOf(anyList(), anyString(), eq(TestCaseRun.class)))
                .thenThrow(new HttpFailure(INTERNAL_SERVER_ERROR, "Failed to parse agent response"));

        var logged = loggedMessagesOf(SingleTestRun.class, () -> assertThat(run.run("agent-1", TEST_CASE, "ui", false)).singleElement()
                .satisfies(run -> {
                    assertThat(run.testExecutionStatus()).isEqualTo(ERROR);
                    assertThat(run.generalErrorMessage()).isEqualTo("Failed to read the test results: Failed to parse agent response");
                }));

        assertThat(logged).containsExactly("The result of test case TC-1 is unreadable: Failed to parse agent response");
    }

    @Test
    void run_shouldPassAFailureWithAStatusOnUnchanged() {
        when(dispatcher.send(any(Message.class), anyString(), any(), isNull())).thenThrow(new HttpFailure(CONFLICT, "Execution agent is busy."));

        assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "manual", true))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(CONFLICT));
        verifyNoInteractions(errors);
    }

    @Test
    void run_shouldPassTheFailureOfTheArtifactsOnUnchanged() {
        when(taskArtifacts.artifactsOf(any(), anyString())).thenThrow(new HttpFailure(INTERNAL_SERVER_ERROR, "Task failed"));

        assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "ui", false)).hasMessage("Task failed");
        verifyNoInteractions(errors);
        verify(taskArtifacts, never()).replyOf(anyList(), anyString(), any());
    }

    @Test
    void run_shouldAnswer500AndRecordTheError_whenTheExecutionFailsOtherwise() {
        var failure = new IllegalStateException("connection refused");
        when(dispatcher.send(any(Message.class), anyString(), any(), isNull())).thenThrow(failure);

        assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "ui", false))
                .isInstanceOfSatisfying(HttpFailure.class, raised -> {
                    assertThat(raised.status()).isEqualTo(INTERNAL_SERVER_ERROR);
                    assertThat(raised).hasMessage("Failed to execute test case TC-1. Error: connection refused");
                });
        verify(errors).fail(INTERNAL_SERVER_ERROR, "Failed to execute test case TC-1. Error: connection refused", null, null, failure);
    }

    @Test
    void run_shouldAnswer500AndRecordTheError_whenReadingTheArtifactsFailsOtherwise() {
        when(taskArtifacts.artifactsOf(any(), anyString())).thenThrow(new IllegalArgumentException("bad artifact"));

        assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "ui", false))
                .hasMessage("Failed to execute test case TC-1. Error: bad artifact");
    }

    @Test
    void run_shouldThrowTheCancellation_withoutRecordingAFailure_whenAnInterruptedDispatchFailsOtherwise() {
        var failure = new IllegalStateException("The call was interrupted");
        when(dispatcher.send(any(Message.class), anyString(), any(), isNull())).thenAnswer(_ -> {
            Thread.currentThread().interrupt();
            throw failure;
        });
        try {
            assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "ui", false)).isExactlyInstanceOf(CancellationException.class)
                    .hasMessage("The execution of test case TC-1 was cancelled.").hasCause(failure);
            verifyNoInteractions(errors);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void run_shouldThrowTheCancellation_withoutRecordingAFailure_whenReadingTheArtifactsFailsAfterAnInterrupt() {
        var failure = new IllegalArgumentException("The read was interrupted");
        when(taskArtifacts.artifactsOf(any(), anyString())).thenAnswer(_ -> {
            Thread.currentThread().interrupt();
            throw failure;
        });
        try {
            assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "ui", false)).isExactlyInstanceOf(CancellationException.class)
                    .hasMessage("Reading the results of test case TC-1 was cancelled.").hasCause(failure);
            verifyNoInteractions(errors);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void run_shouldPassTheCancellationOfTheDispatchOn() {
        when(dispatcher.send(any(Message.class), anyString(), any(), isNull())).thenThrow(new CancellationException("cancelled"));

        assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "ui", false)).isExactlyInstanceOf(CancellationException.class);
        verifyNoInteractions(errors);
    }

    @Test
    void run_shouldPassAnErrorOfTheDispatchOnUnchanged() {
        when(dispatcher.send(any(Message.class), anyString(), any(), isNull())).thenThrow(new OutOfMemoryError("heap"));

        assertThatThrownBy(() -> run.run("agent-1", TEST_CASE, "ui", false)).isExactlyInstanceOf(OutOfMemoryError.class);
        verifyNoInteractions(errors);
        verify(taskArtifacts, never()).artifactsOf(any(), anyString());
    }

    private void replyWith(TestCaseRun reported) {
        when(taskArtifacts.replyOf(anyList(), anyString(), eq(TestCaseRun.class))).thenReturn(new AgentReply.Result<>(reported));
    }

    private List<TestCase> sentTestCases() {
        var messages = ArgumentCaptor.forClass(Message.class);
        verify(dispatcher, atLeastOnce()).send(messages.capture(), anyString(), any(), isNull());
        return messages.getAllValues().stream()
                .map(message -> ((DataPart) message.parts().getFirst()).data())
                .map(data -> JsonMappers.fromData(data, TestCase.class))
                .toList();
    }

    private static TestCaseRun reported(Instant start, Instant end, String systemDescription) {
        return new TestCaseRun(List.of(), "", "Login works", PASSED, "", List.of(), start, end, systemDescription, null, null, null,
                List.of());
    }

    private static DispatchedTask dispatched(String agentId) {
        return new DispatchedTask("task-1", agentId, card("Routed agent", "2.5"), "remote-1", new TaskStatus(TASK_STATE_COMPLETED),
                List.of());
    }

    static AgentCard card(String name, String version) {
        return AgentCard.builder().name(name).description("An execution agent").version(version)
                .capabilities(AgentCapabilities.builder().streaming(true).build()).defaultInputModes(List.of("application/json"))
                .defaultOutputModes(List.of("text")).skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://exec-host:8001"))).build();
    }
}
