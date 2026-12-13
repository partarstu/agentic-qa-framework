// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.stream.Stream;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.security.SecretRegistry;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.utils.JsonMappers;
import io.opentelemetry.api.OpenTelemetry;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

import org.mockito.ArgumentMatchers;

@ExtendWith(MockitoExtension.class)
class AbstractAgentExecutorTest {
    private static final BudgetManager BUDGET_MANAGER = new BudgetManager(new AgentConfig());
    private static final String AGENT_MODEL = "openai:gpt-test";
    private static final ModelPricing PRICING =
            ModelPricing.fromJson("{\"gpt-test\": {\"input\": 1.0, \"output\": 2.0, \"cacheRead\": 0.5}}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SENSITIVE_KEYS = Pattern.compile("(?i).*password.*");
    private static final Instant START = Instant.parse("2026-11-18T08:05:03Z");
    private static final TestStepResult STEP_RESULT = new TestStepResult(new TestStep("Log in", List.of(), "Logged in"), FAILURE,
            "Wrong password", "The login page", START, START);
    private static final TestCase TEST_CASE = new TestCase("test-case", List.of(), List.of(),
            List.of(new TestStep("Log in", List.of(), "Logged in")));
    private static final List<Part<?>> TEST_CASE_PARTS = List.of(new DataPart(JsonMappers.toData(TEST_CASE)));

    @Mock
    private RequestContext requestContext;
    @Mock
    private AgentEmitter agentEmitter;
    @Mock
    private Task task;

    private TestAgentExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new TestAgentExecutor();
    }

    @Test
    void execute_shouldSubmitTask_whenTaskIsNull() {
        when(requestContext.getTask()).thenReturn(null);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(agentEmitter.newAgentMessage(anyList(), any())).thenReturn(new Message(Message.Role.ROLE_USER, List.of(new TextPart("dummy", null)), "id", null, null, null, null, null));

        TestExecutionResult result = new TestExecutionResult(
                "test-case",
                TestExecutionStatus.PASSED,
                Collections.emptyList(),
                Collections.emptyList(),
                Instant.now(),
                Instant.now(),
                null,
                null,
                null);
        executor.setResultToReturn(result);

        executor.execute(requestContext, agentEmitter);

        verify(agentEmitter).submit(); // Verified because context.getTask() is null
        verify(agentEmitter).startWork();
        verify(agentEmitter).complete(any(Message.class));
    }

    @Test
    void execute_shouldNotSubmitTask_whenTaskIsNotNull() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(agentEmitter.newAgentMessage(anyList(), any())).thenReturn(new Message(Message.Role.ROLE_USER, List.of(new TextPart("dummy", null)), "id", null, null, null, null, null));

        TestExecutionResult result = new TestExecutionResult(
                "test-case",
                TestExecutionStatus.PASSED,
                Collections.emptyList(),
                Collections.emptyList(),
                Instant.now(),
                Instant.now(),
                null,
                null,
                null);
        executor.setResultToReturn(result);

        executor.execute(requestContext, agentEmitter);

        verify(agentEmitter, never()).submit();
        verify(agentEmitter).startWork();
        verify(agentEmitter).complete(any(Message.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void execute_shouldFailTheTaskWithTheReason_whenTheMessageCarriesNoTestCase() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, List.of(new TextPart("run the login test", null)), "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);

        executor.execute(requestContext, agentEmitter);

        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        verify(agentEmitter).startWork();
        verify(agentEmitter).newAgentMessage(partsCaptor.capture(), any());
        assertThat(((TextPart) partsCaptor.getValue().getFirst()).text())
                .isEqualTo("The message must carry exactly one data part with the test case, but carries 0");
        verify(agentEmitter).fail(ArgumentMatchers.<Message>any());
        assertThat(executor.hasRun()).isFalse();
    }

    @ParameterizedTest
    @MethodSource("incompleteTestCases")
    @SuppressWarnings("unchecked")
    void execute_shouldFailTheTaskWithoutRunningIt_whenTheTestCaseHasNoNameOrNoExecutableStep(TestCase incomplete) {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        when(requestContext.getMessage()).thenReturn(new Message(Message.Role.ROLE_USER,
                List.of(new DataPart(JsonMappers.toData(incomplete))), "msg-1", null, null, null, null, null));

        executor.execute(requestContext, agentEmitter);

        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        verify(agentEmitter).newAgentMessage(partsCaptor.capture(), any());
        assertThat(((TextPart) partsCaptor.getValue().getFirst()).text()).isEqualTo(AbstractAgentExecutor.INCOMPLETE_TEST_CASE);
        assertThat(executor.hasRun()).isFalse();
    }

    static Stream<TestCase> incompleteTestCases() {
        var step = new TestStep("Log in", List.of(), "");
        return Stream.of(new TestCase(" ", List.of(), List.of(), List.of(step)), new TestCase("Login", List.of(), List.of(), List.of()),
                new TestCase("Login", List.of(), List.of(), List.of(new TestStep(" ", List.of(), ""))));
    }

    @Test
    void execute_shouldResetTheSecretsWithTheAgentsKeyPattern_beforeTheRun() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        when(requestContext.getMessage()).thenReturn(new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null, null,
                null, null));
        when(agentEmitter.newAgentMessage(anyList(), any())).thenAnswer(invocation -> new Message(Message.Role.ROLE_AGENT,
                invocation.getArgument(0), "id", null, null, null, null, null));
        SecretRegistry.global().reset(SENSITIVE_KEYS);
        SecretRegistry.global().register("user_password", "left-from-the-last-task");
        assertThat(SecretRegistry.global().redact("left-from-the-last-task")).isNotEqualTo("left-from-the-last-task");
        executor.setResultToReturn(passedResult());

        try {
            executor.execute(requestContext, agentEmitter);
            assertThat(executor.receivedTestCase()).isEqualTo(TEST_CASE);
            assertThat(SecretRegistry.global().redact("left-from-the-last-task")).isEqualTo("left-from-the-last-task");
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }
    }

    @Test
    void execute_shouldFailTask_whenExceptionDuringExecution() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);

        executor.setThrowException(true);

        executor.execute(requestContext, agentEmitter);

        verify(agentEmitter).startWork();
        verify(agentEmitter).fail(ArgumentMatchers.<Message>any());
    }

    @Test
    void execute_shouldFailTheTask_whenTheExecutionEndsWithAnError() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        when(requestContext.getMessage()).thenReturn(new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1",
                null, null, null, null, null));
        when(agentEmitter.newAgentMessage(anyList(), any())).thenAnswer(invocation -> new Message(Message.Role.ROLE_AGENT,
                invocation.getArgument(0), "id", null, null, null, null, null));
        executor.setErrorToThrow(new LinkageError("native library missing"));

        executor.execute(requestContext, agentEmitter);

        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
        verify(agentEmitter).fail(messageCaptor.capture());
        assertThat(((TextPart) messageCaptor.getValue().parts().getFirst()).text())
                .isEqualTo("Error during task execution: native library missing");
    }

    @Test
    @SuppressWarnings("unchecked")
    void execute_shouldFailTheTaskWithTheReasonOfThePromptGuard_whenItRejectsTheInput() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        when(requestContext.getMessage()).thenReturn(new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1",
                null, null, null, null, null));
        executor.setExceptionToThrow(new PromptGuardException("Prompt injection attack detected in the user prompt."));

        executor.execute(requestContext, agentEmitter);

        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        verify(agentEmitter).newAgentMessage(partsCaptor.capture(), any());
        assertThat(((TextPart) partsCaptor.getValue().getFirst()).text()).isEqualTo("Prompt injection attack detected in the user prompt.");
        verify(agentEmitter).fail(ArgumentMatchers.<Message>any());
    }

    @Test
    void execute_shouldFlushCapturedLogsBeforeFailingTheTask_whenExceptionDuringExecution() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);

        executor.setThrowException(true);
        executor.addLogToEmit("line before the failure");

        executor.execute(requestContext, agentEmitter);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        var inOrder = inOrder(agentEmitter);
        inOrder.verify(agentEmitter).addArtifact(partsCaptor.capture(), anyString(), eq("logs"), any(),
                eq(false), eq(true));
        inOrder.verify(agentEmitter).fail(ArgumentMatchers.<Message>any());
        FileWithBytes logFile = (FileWithBytes) ((FilePart) partsCaptor.getValue().getFirst()).file();
        String logText = new String(Base64.getDecoder().decode(logFile.bytes()), StandardCharsets.UTF_8);
        assertThat(logText).contains("line before the failure");
    }

    @Test
    void execute_shouldEmitTheCostedAgentUsageArtifactBeforeCompletingTheTask() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(agentEmitter.newAgentMessage(anyList(), any())).thenReturn(message);
        executor.setResultToReturn(new TestExecutionResult("test-case", TestExecutionStatus.PASSED, Collections.emptyList(),
                Collections.emptyList(), Instant.now(), Instant.now(), null, null, null));
        var record = new TokenUsageRecord("execute_test_step", "openai", "gpt-test", "gpt-test", "gpt-test", null, 1, 10, 20, 5, 0, 0, 700);
        executor.setTokensToConsume(record);

        executor.execute(requestContext, agentEmitter);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        var inOrder = inOrder(agentEmitter);
        inOrder.verify(agentEmitter).addArtifact(partsCaptor.capture(), isNull(), eq("agentUsage"), isNull());
        inOrder.verify(agentEmitter).complete(any(Message.class));
        var file = (FileWithBytes) ((FilePart) partsCaptor.getValue().getFirst()).file();
        var usage = JsonMappers.fromJson(new String(Base64.getDecoder().decode(file.bytes()), StandardCharsets.UTF_8), AgentUsage.class);
        assertThat(usage).isEqualTo(AgentUsage.of(AGENT_MODEL, List.of(record), PRICING));
        assertThat(usage.modelName()).isEqualTo("gpt-test");
        assertThat(usage.costUsd()).isCloseTo((5 * 1.0 + 5 * 0.5 + 20 * 2.0) / 1_000_000, within(1e-15));
        assertThat(BUDGET_MANAGER.releaseTask("task-123")).isEmpty();
    }

    @Test
    void execute_shouldCompleteWithTheRunAsTestCaseRunJson_inTheFinalArtifactAndTheCompletionMessage() throws Exception {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        when(requestContext.getMessage()).thenReturn(new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1",
                null, null, null, null, null));
        when(agentEmitter.newAgentMessage(anyList(), any())).thenAnswer(invocation -> new Message(Message.Role.ROLE_AGENT,
                invocation.getArgument(0), "id", null, null, null, null, null));
        var result = new TestExecutionResult("test-case", TestExecutionStatus.FAILED, List.of(), List.of(STEP_RESULT), START, START,
                "Wrong password", null, List.of("a log line"));
        executor.setResultToReturn(result);

        executor.execute(requestContext, agentEmitter);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        verify(agentEmitter).addArtifact(partsCaptor.capture(), isNull(), eq("agentExecutionResult"), isNull());
        var resultJson = ((TextPart) partsCaptor.getValue().getFirst()).text();
        assertThat(resultJson).isEqualTo(JsonMappers.toJson(TestCaseRun.of(result)));
        assertThat(JSON.readTree(resultJson).path("testExecutionStatus").textValue()).isEqualTo("FAILED");
        assertThat(partsCaptor.getValue()).hasSize(2).last().isInstanceOf(FilePart.class);
        ArgumentCaptor<Message> completion = ArgumentCaptor.forClass(Message.class);
        verify(agentEmitter).complete(completion.capture());
        assertThat(((TextPart) completion.getValue().parts().getFirst()).text()).isEqualTo(resultJson);
    }

    @Test
    void execute_shouldStreamEachStepResultAsStepRunJson_withTheRegisteredSecretsRedacted() throws Exception {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        when(requestContext.getMessage()).thenReturn(new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1",
                null, null, null, null, null));
        when(agentEmitter.newAgentMessage(anyList(), any())).thenAnswer(invocation -> new Message(Message.Role.ROLE_AGENT,
                invocation.getArgument(0), "id", null, null, null, null, null));
        executor.setSecretToRegister("user_password", "s3cr3t-value");
        var leakingStep = new TestStepResult(new TestStep("Log in", List.of("s3cr3t-value"), "Logged in"), FAILURE,
                "Rejected s3cr3t-value", "The login page", START, START);
        executor.setStepResultToEmit(leakingStep);
        executor.setResultToReturn(new TestExecutionResult("test-case", TestExecutionStatus.FAILED, List.of(), List.of(leakingStep), START,
                START, "Rejected s3cr3t-value", null, null));

        try {
            executor.execute(requestContext, agentEmitter);
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> stepParts = ArgumentCaptor.forClass(List.class);
        verify(agentEmitter).addArtifact(stepParts.capture(), isNull(), eq("testStepResult"), isNull());
        var stepJson = ((TextPart) stepParts.getValue().getFirst()).text();
        var placeholder = SecretRegistry.placeholderFor("user_password");
        assertThat(JsonMappers.fromJson(stepJson, StepRun.class)).isEqualTo(new StepRun("Log in", List.of(placeholder), "Logged in",
                "The login page", FAILURE, "Rejected %s".formatted(placeholder), Instant.parse("2026-11-18T08:05:03+00:00"), Instant.parse("2026-11-18T08:05:03+00:00")));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> finalParts = ArgumentCaptor.forClass(List.class);
        verify(agentEmitter).addArtifact(finalParts.capture(), isNull(), eq("agentExecutionResult"), isNull());
        assertThat(((TextPart) finalParts.getValue().getFirst()).text()).doesNotContain("s3cr3t-value").contains(placeholder);
    }

    @Test
    void execute_shouldEmitTheAgentUsageArtifactBeforeFailingTheTask() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        executor.setThrowException(true);
        executor.setTokensToConsume(new TokenUsageRecord("execute_test_step", "openai", "gpt-test", "gpt-test", "gpt-test", null, 1, 10,
                20, 0, 0, 0, 700));

        executor.execute(requestContext, agentEmitter);

        var inOrder = inOrder(agentEmitter);
        inOrder.verify(agentEmitter).addArtifact(anyList(), isNull(), eq("agentUsage"), isNull());
        inOrder.verify(agentEmitter).fail(ArgumentMatchers.<Message>any());
    }

    @Test
    void cancel_shouldCancel_whenStateIsValid() {
        when(requestContext.getTask()).thenReturn(task);
        when(task.status()).thenReturn(new TaskStatus(TaskState.TASK_STATE_SUBMITTED, null, null));

        executor.cancel(requestContext, agentEmitter);

        verify(agentEmitter).cancel();
    }

    @Test
    void cancel_shouldThrowTaskNotCancelableError_whenStateIsCanceled() {
        when(requestContext.getTask()).thenReturn(task);
        when(task.status()).thenReturn(new TaskStatus(TaskState.TASK_STATE_CANCELED, null, null));

        assertThatThrownBy(() -> executor.cancel(requestContext, agentEmitter))
                .isInstanceOf(org.a2aproject.sdk.spec.TaskNotCancelableError.class);
    }

    @Test
    void cancel_shouldThrowTaskNotCancelableError_whenStateIsCompleted() {
        when(requestContext.getTask()).thenReturn(task);
        when(task.status()).thenReturn(new TaskStatus(TaskState.TASK_STATE_COMPLETED, null, null));

        assertThatThrownBy(() -> executor.cancel(requestContext, agentEmitter))
                .isInstanceOf(org.a2aproject.sdk.spec.TaskNotCancelableError.class);
    }

    @Test
    void cancel_shouldInterruptRunningExecutionAndNotEmitTerminalEvent() throws Exception {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(task.status()).thenReturn(new TaskStatus(TaskState.TASK_STATE_WORKING, null, null));
        executor.setResultToReturn(passedResult());
        executor.setBlockUntilInterrupted(true);

        Thread executionThread = new Thread(() -> executor.execute(requestContext, agentEmitter));
        executionThread.start();
        // Wait until the test case execution is actually running before cancelling it.
        assertThat(executor.awaitExecutionStarted()).isTrue();

        executor.cancel(requestContext, agentEmitter);
        executionThread.join(5_000);

        assertThat(executionThread.isAlive()).isFalse();
        verify(agentEmitter).cancel();
        verify(agentEmitter, never()).complete(any(Message.class));
        verify(agentEmitter, never()).fail(ArgumentMatchers.<Message>any());
    }

    @Test
    void cancel_shouldEndTheInterruptedExecutionWithoutAnErrorLine_whenItFailsOnItsCancel() {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(task.status()).thenReturn(new TaskStatus(TaskState.TASK_STATE_WORKING, null, null));
        executor.setBlockUntilInterrupted(true);

        var logged = loggedMessagesOf(AbstractAgentExecutor.class, () -> {
            Thread executionThread = new Thread(() -> executor.execute(requestContext, agentEmitter));
            executionThread.start();
            try {
                assertThat(executor.awaitExecutionStarted()).isTrue();
                executor.cancel(requestContext, agentEmitter);
                executionThread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        assertThat(logged).contains("The execution of the test case of task task-123 ended by its cancel: Execution interrupted")
                .doesNotContain("Got exception during the execution of the test case.");
        verify(agentEmitter, never()).fail(ArgumentMatchers.<Message>any());
    }

    @Test
    void execute_shouldStreamLogLinesAsLogFileArtifacts() {
        when(requestContext.getTask()).thenReturn(null);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(agentEmitter.newAgentMessage(anyList(), any())).thenReturn(new Message(Message.Role.ROLE_USER, List.of(new TextPart("dummy", null)), "id", null, null, null, null, null));

        executor.setResultToReturn(passedResult());
        executor.addLogToEmit("first line");
        executor.addLogToEmit("second line");

        executor.execute(requestContext, agentEmitter);

        // Both lines are batched and flushed as the single, last chunk of the log artifact after execution completes.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        verify(agentEmitter).addArtifact(partsCaptor.capture(), anyString(), eq("logs"), any(), eq(false), eq(true));
        FileWithBytes logFile = (FileWithBytes) ((FilePart) partsCaptor.getValue().getFirst()).file();
        assertThat(logFile.mimeType()).isEqualTo("text/plain");
        String logText = new String(Base64.getDecoder().decode(logFile.bytes()), StandardCharsets.UTF_8);
        assertThat(logText).contains("first line").contains("second line");
        verify(agentEmitter).complete(any(Message.class));
    }

    @Test
    void execute_shouldStreamCurrentActivityWhenStepStarts() {
        when(requestContext.getTask()).thenReturn(null);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(agentEmitter.newAgentMessage(anyList(), any())).thenAnswer(invocation ->
                new Message(Message.Role.ROLE_AGENT, invocation.getArgument(0), "msg-2", null, null, null, null, null));

        executor.setResultToReturn(passedResult());
        executor.setStepToStart(new TestStep("click the button", null, null));

        executor.execute(requestContext, agentEmitter);

        // The step-about-to-run is streamed as a WORKING status update before its result, as a human-readable line,
        // and the run completes.
        assertThat(captureActivityText()).contains("Executing test step").contains("click the button");
        verify(agentEmitter).complete(any(Message.class));
    }

    @Test
    void execute_shouldStreamCurrentActivityWhenPreconditionStarts() {
        when(requestContext.getTask()).thenReturn(null);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(agentEmitter.newAgentMessage(anyList(), any())).thenAnswer(invocation ->
                new Message(Message.Role.ROLE_AGENT, invocation.getArgument(0), "msg-2", null, null, null, null, null));

        executor.setResultToReturn(passedResult());
        executor.setPreconditionToStart("user is logged in");

        executor.execute(requestContext, agentEmitter);

        assertThat(captureActivityText()).contains("Handling precondition").contains("user is logged in");
        verify(agentEmitter).complete(any(Message.class));
    }

    @Test
    void execute_shouldStreamStatusMessageAsWorkingStatus() {
        when(requestContext.getTask()).thenReturn(null);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);
        when(agentEmitter.newAgentMessage(anyList(), any())).thenAnswer(invocation ->
                new Message(Message.Role.ROLE_AGENT, invocation.getArgument(0), "msg-2", null, null, null, null, null));

        executor.setResultToReturn(passedResult());
        executor.setStatusToEmit("Waiting for operator: confirmation");

        executor.execute(requestContext, agentEmitter);

        assertThat(captureActivityText()).isEqualTo("Waiting for operator: confirmation");
        verify(agentEmitter).complete(any(Message.class));
    }

    @Test
    void isCancelled_shouldBeTrueInsideTheRunningTask_onlyAfterItsCancel() throws Exception {
        startBlockingExecution();
        assertThat(executor.isCancelled()).isFalse();

        executor.cancel(requestContext, agentEmitter);
        executionThread.join(5_000);

        assertThat(executor.cancelSeenByExecution()).isTrue();
        assertThat(executor.isCancelled()).isFalse();
    }

    @Test
    void cancel_shouldLeaveTheRunningTaskRunning_whenAnotherTaskIsCancelled() throws Exception {
        startBlockingExecution();
        var otherContext = mock(RequestContext.class);
        var otherEmitter = mock(AgentEmitter.class);
        when(otherContext.getTaskId()).thenReturn("task-other");

        executor.cancel(otherContext, otherEmitter);

        verify(otherEmitter).cancel();
        assertThat(executor.isCancelled()).isFalse();
        assertThat(executionThread.isAlive()).isTrue();
        executor.cancel(requestContext, agentEmitter);
        executionThread.join(5_000);
        assertThat(executionThread.isAlive()).isFalse();
    }

    private Thread executionThread;

    private void startBlockingExecution() throws InterruptedException {
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-123");
        when(requestContext.getMessage()).thenReturn(new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1",
                null, null, null, null, null));
        when(task.status()).thenReturn(new TaskStatus(TaskState.TASK_STATE_WORKING, null, null));
        executor.setResultToReturn(passedResult());
        executor.setBlockUntilInterrupted(true);
        executionThread = new Thread(() -> executor.execute(requestContext, agentEmitter));
        executionThread.start();
        assertThat(executor.awaitExecutionStarted()).isTrue();
    }

    /**
     * Captures the message streamed as the {@code WORKING} status update and returns the human-readable activity line
     * it carries.
     */
    private String captureActivityText() {
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
        verify(agentEmitter).updateStatus(eq(TaskState.TASK_STATE_WORKING), messageCaptor.capture());
        return ((TextPart) messageCaptor.getValue().parts().getFirst()).text();
    }

    @Test
    void execute_shouldFailTask_whenFinalArtifactCreationFails() {
        when(requestContext.getTask()).thenReturn(null);
        when(requestContext.getTaskId()).thenReturn("task-123");
        Message message = new Message(Message.Role.ROLE_USER, TEST_CASE_PARTS, "msg-1", null, null,
                null, null, null);
        when(requestContext.getMessage()).thenReturn(message);

        executor.setResultToReturn(passedResult());
        executor.setThrowOnFinalArtifacts(true);

        executor.execute(requestContext, agentEmitter);

        verify(agentEmitter).fail(ArgumentMatchers.<Message>any());
    }

    private static TestExecutionResult passedResult() {
        return new TestExecutionResult(
                "test-case",
                TestExecutionStatus.PASSED,
                Collections.emptyList(),
                Collections.emptyList(),
                Instant.now(),
                Instant.now(),
                null,
                null,
                null);
    }

    // Implementation stub
    static class TestAgentExecutor extends AbstractAgentExecutor {
        private TestExecutionResult resultToReturn = passedResult();
        private boolean throwException = false;
        private RuntimeException exceptionToThrow = null;
        private Error errorToThrow = null;

        public void setErrorToThrow(Error errorToThrow) {
            this.errorToThrow = errorToThrow;
        }
        private boolean throwOnFinalArtifacts = false;
        private final List<String> logsToEmit = new ArrayList<>();
        private TestStep stepToStart = null;
        private String preconditionToStart = null;
        private String statusToEmit = null;
        private boolean blockUntilInterrupted = false;
        private TokenUsageRecord tokensToConsume = null;
        private TestStepResult stepResultToEmit = null;
        private final CountDownLatch executionStarted = new CountDownLatch(1);
        private volatile boolean cancelSeenByExecution = false;
        private Map.Entry<String, String> secretToRegister = null;
        private volatile TestCase receivedTestCase = null;

        TestAgentExecutor() {
            super(BUDGET_MANAGER, new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"), "Test Agent", pricedConfig());
        }

        private static AgentConfig pricedConfig() {
            var config = mock(AgentConfig.class);
            when(config.getModelName()).thenReturn(AGENT_MODEL);
            when(config.telemetry()).thenReturn(new TelemetrySettings(null, null, PRICING));
            lenient().when(config.getSensitiveDataKeyPattern()).thenReturn(SENSITIVE_KEYS);
            return config;
        }

        void setSecretToRegister(String key, String value) {
            this.secretToRegister = Map.entry(key, value);
        }

        boolean hasRun() {
            return receivedTestCase != null;
        }

        TestCase receivedTestCase() {
            return receivedTestCase;
        }

        public void setStepResultToEmit(TestStepResult stepResultToEmit) {
            this.stepResultToEmit = stepResultToEmit;
        }

        public boolean cancelSeenByExecution() {
            return cancelSeenByExecution;
        }

        public void setBlockUntilInterrupted(boolean blockUntilInterrupted) {
            this.blockUntilInterrupted = blockUntilInterrupted;
        }

        public boolean awaitExecutionStarted() throws InterruptedException {
            return executionStarted.await(5, TimeUnit.SECONDS);
        }

        public void setResultToReturn(TestExecutionResult result) {
            this.resultToReturn = result;
        }

        public void setStepToStart(TestStep stepToStart) {
            this.stepToStart = stepToStart;
        }

        public void setPreconditionToStart(String preconditionToStart) {
            this.preconditionToStart = preconditionToStart;
        }

        public void setStatusToEmit(String statusToEmit) {
            this.statusToEmit = statusToEmit;
        }

        public void setThrowException(boolean throwException) {
            this.throwException = throwException;
        }

        public void setExceptionToThrow(RuntimeException exceptionToThrow) {
            this.exceptionToThrow = exceptionToThrow;
        }

        public void setThrowOnFinalArtifacts(boolean throwOnFinalArtifacts) {
            this.throwOnFinalArtifacts = throwOnFinalArtifacts;
        }

        public void addLogToEmit(String logLine) {
            this.logsToEmit.add(logLine);
        }

        public void setTokensToConsume(TokenUsageRecord tokensToConsume) {
            this.tokensToConsume = tokensToConsume;
        }

        @Override
        protected @NotNull TestExecutionResult executeTestCase(@NotNull TestCase testCase, @NotNull StreamingEventEmitter eventEmitter) {
            receivedTestCase = testCase;
            if (secretToRegister != null) {
                SecretRegistry.global().register(secretToRegister.getKey(), secretToRegister.getValue());
            }
            if (tokensToConsume != null) {
                BUDGET_MANAGER.consumeTokens(tokensToConsume);
            }
            if (throwException) {
                logsToEmit.forEach(eventEmitter::emitLog);
                throw new RuntimeException("Simulated error");
            }
            if (errorToThrow != null) {
                throw errorToThrow;
            }
            if (exceptionToThrow != null) {
                throw exceptionToThrow;
            }
            if (blockUntilInterrupted) {
                executionStarted.countDown();
                try {
                    new CountDownLatch(1).await(); // released only by interruption from cancel()
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cancelSeenByExecution = isCancelled();
                    throw new RuntimeException("Execution interrupted", e);
                }
            }
            if (stepToStart != null) {
                eventEmitter.emitStepStarted(stepToStart);
            }
            if (preconditionToStart != null) {
                eventEmitter.emitPreconditionStarted(preconditionToStart);
            }
            if (statusToEmit != null) {
                eventEmitter.emitStatus(statusToEmit);
            }
            if (stepResultToEmit != null) {
                eventEmitter.emitStepResult(stepResultToEmit);
            }
            logsToEmit.forEach(eventEmitter::emitLog);
            return resultToReturn;
        }

        @Override
        protected List<Part<?>> buildFinalArtifactParts(TestExecutionResult result) {
            if (throwOnFinalArtifacts) {
                throw new RuntimeException("Simulated artifact error");
            }
            return List.of();
        }
    }
}
