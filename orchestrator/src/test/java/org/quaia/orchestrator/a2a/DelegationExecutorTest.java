// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.a2a;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.core.clients.delegation.DelegationRequest;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static io.javalin.http.HttpStatus.NOT_FOUND;
import static io.javalin.http.HttpStatus.REQUEST_TIMEOUT;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_AGENT;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

@ExtendWith(MockitoExtension.class)
class DelegationExecutorTest {
    private static final String CAPABILITY = "Summarize the release notes";
    private static final Map<String, Object> TEST_CASE =
            Map.of("name", "Order a lamp", "steps", List.of(Map.of("action", "Open the catalog")));
    private static final String TASK_ID = "task-1";

    @Mock
    private TaskDispatcher dispatcher;
    @Mock
    private TaskArtifacts taskArtifacts;
    @Mock
    private ErrorRecorder errors;
    @Mock
    private RequestContext context;
    @Mock
    private AgentEmitter emitter;

    private DelegationExecutor executor;

    @BeforeEach
    void setUp() {
        lenient().when(context.getTaskId()).thenReturn(TASK_ID);
        lenient().when(emitter.newAgentMessage(anyList(), any())).thenAnswer(invocation ->
                new Message(ROLE_AGENT, invocation.getArgument(0), "reply-1", null, null, null, null, null));
        executor = new DelegationExecutor(dispatcher, taskArtifacts, errors);
    }

    @Test
    void execute_shouldSendThePayloadAsOneDataPartToTheAgentRoutingPicks_andCompleteWithItsArtifacts() {
        var selection = artifact("agentExecutionResult", new DataPart(Map.of("items", List.of())));
        var report = artifact("logs", new TextPart("done"));
        delegatingTo(List.of(selection, report));

        executor.execute(context, emitter);

        var message = ArgumentCaptor.forClass(Message.class);
        verify(dispatcher).delegate(message.capture(), eq(CAPABILITY), eq(CAPABILITY), eq(Duration.ofSeconds(900)));
        assertThat(message.getValue().role()).isEqualTo(ROLE_USER);
        assertThat(message.getValue().parts()).singleElement().isInstanceOfSatisfying(DataPart.class,
                part -> assertThat(part.data()).isEqualTo(TEST_CASE));
        var order = inOrder(emitter);
        order.verify(emitter).startWork();
        order.verify(emitter).addArtifact(selection.parts(), null, "agentExecutionResult", null);
        order.verify(emitter).addArtifact(report.parts(), null, "logs", null);
        order.verify(emitter).complete();
        verifyNoInteractions(errors);
    }

    @Test
    void execute_shouldNameTheDispatchedTaskAndItsFailuresByTheTaskName_whenTheRequestHasOne() {
        var taskName = "Summarize the notes of release 1.2 of PROJ-1";
        var refused = new IllegalStateException("refused");
        receiving(delegation(Map.of("taskName", taskName)));
        when(dispatcher.delegate(any(), eq(CAPABILITY), eq(taskName), any())).thenThrow(refused);

        executor.execute(context, emitter);

        var reason = "Delegating the task '%s' failed: refused".formatted(taskName);
        assertThat(failureReason()).isEqualTo(reason);
        verify(errors).record(reason, null, null, refused);
    }

    @Test
    void execute_shouldCheckTheArtifactsUnderTheTaskName_whenTheRequestHasOne() {
        var taskName = "Summarize the notes of release 1.2 of PROJ-1";
        var task = task();
        receiving(delegation(Map.of("taskName", taskName)));
        when(dispatcher.delegate(any(), eq(CAPABILITY), eq(taskName), any())).thenReturn(task);
        when(taskArtifacts.artifactsOf(task, taskName)).thenReturn(List.of(artifact("result", new TextPart("x"))));

        executor.execute(context, emitter);

        verify(emitter).complete();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "NONE", value = {"NONE", "''"})
    void execute_shouldAddAnArtifactWithoutAName_whenTheAgentGaveItNone(@Nullable String name) {
        var unnamed = artifact(name, new TextPart("result"));
        delegatingTo(List.of(unnamed));

        executor.execute(context, emitter);

        verify(emitter).addArtifact(unnamed.parts(), null, null, null);
    }

    @ParameterizedTest
    @CsvSource({"5000, PT30M", "1800, PT30M", "1799.5, PT29M59.5S", "0.25, PT0.25S"})
    void execute_shouldCapTheRequestedTimeout_atTheMaximum(double timeoutSeconds, Duration expected) {
        receiving(delegation(Map.of("timeoutSeconds", timeoutSeconds)));
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenReturn(task());
        when(taskArtifacts.artifactsOf(any(), anyString())).thenReturn(List.of(artifact("result", new TextPart("x"))));

        executor.execute(context, emitter);

        verify(dispatcher).delegate(any(), eq(CAPABILITY), eq(CAPABILITY), eq(expected));
        assertThat(DelegationRequest.MAX_TIMEOUT).isEqualTo(Duration.ofSeconds(1800));
    }

    static Stream<Arguments> sendPathFailures() {
        return Stream.of(
                arguments(new HttpFailure(NOT_FOUND, "No registered agent can execute the task.")),
                arguments(new HttpFailure(REQUEST_TIMEOUT, "Task timed out while waiting for completion.")));
    }

    @ParameterizedTest
    @MethodSource("sendPathFailures")
    void execute_shouldFailTheTaskWithTheReasonOfTheSendPath_whichRecordedItAlready(HttpFailure failure) {
        receiving(delegation(Map.of()));
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenThrow(failure);

        executor.execute(context, emitter);

        assertThat(failureReason()).isEqualTo(failure.getMessage());
        verifyNoInteractions(errors);
        verify(emitter, never()).complete();
    }

    @Test
    void execute_shouldFailTheTaskWithTheReasonOfTheArtifactCheck_whenTheAgentFailed() {
        var failure = new HttpFailure(INTERNAL_SERVER_ERROR,
                "Task for Summarize the release notes has an unexpected status 'TASK_STATE_FAILED'. Root cause: "
                        + "The test case name is blank");
        receiving(delegation(Map.of()));
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenReturn(task());
        when(taskArtifacts.artifactsOf(any(), eq(CAPABILITY))).thenThrow(failure);

        executor.execute(context, emitter);

        assertThat(failureReason()).isEqualTo(failure.getMessage());
    }

    @Test
    void execute_shouldFailAndRecordTheError_whenSendingFailsUnexpectedly() {
        var refused = new IllegalStateException("refused");
        receiving(delegation(Map.of()));
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenThrow(refused);

        executor.execute(context, emitter);

        var reason = "Delegating the task 'Summarize the release notes' failed: refused";
        assertThat(failureReason()).isEqualTo(reason);
        verify(errors).record(reason, null, null, refused);
    }

    @Test
    void execute_shouldFailRecordAndRethrowAnError_unchanged() {
        var error = new OutOfMemoryError("heap");
        receiving(delegation(Map.of()));
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenThrow(error);

        assertThatThrownBy(() -> executor.execute(context, emitter)).isSameAs(error);

        var reason = "Delegating the task 'Summarize the release notes' failed: heap";
        assertThat(failureReason()).isEqualTo(reason);
        verify(errors).record(reason, null, null, error);
    }

    @Test
    void execute_shouldEndTheTaskAsCanceled_whenTheDelegationIsCancelledOtherwiseThanByACancelOfTheTask() {
        receiving(delegation(Map.of()));
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenThrow(new CancellationException("stopped"));

        executor.execute(context, emitter);

        verify(emitter).cancel();
        verify(emitter, never()).fail(any(Message.class));
        verifyNoInteractions(errors);
    }

    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                arguments(List.of(new TextPart("Summarize the notes of this release"))),
                arguments(List.of(delegation(Map.of()), delegation(Map.of()))),
                arguments(List.of(delegation(Map.of("capability", "")))),
                arguments(List.of(delegation(Map.of("timeoutSeconds", 0)))),
                arguments(List.of(delegation(Map.of("command", "drop")))),
                arguments(List.of(delegation(Map.of("payload", Map.of("blob", "x".repeat(1_000_001)))))));
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void execute_shouldFailAndRecordAnInvalidRequest_withoutSendingIt(List<Part<?>> parts) {
        receiving(parts.toArray(Part<?>[]::new));

        executor.execute(context, emitter);

        var reason = failureReason();
        assertThat(reason).startsWith("Invalid delegation request: ");
        verify(errors).record(eq(reason), isNull(), isNull(), any(IllegalArgumentException.class));
        verifyNoInteractions(dispatcher);
    }

    @Test
    void execute_shouldFailAnInvalidRequest_whenTheMessageIsMissing() {
        when(context.getMessage()).thenReturn(null);

        executor.execute(context, emitter);

        assertThat(failureReason())
                .isEqualTo("Invalid delegation request: The message must carry exactly one data part with the delegation request, but carries 0");
    }

    @Test
    void cancel_shouldStopTheRunningDelegation_andEndTheTaskAsCanceledWithoutAResult() throws Exception {
        receiving(delegation(Map.of()));
        var sending = new CountDownLatch(1);
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenAnswer(_ -> {
            sending.countDown();
            try {
                new CountDownLatch(1).await(10, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Task 'Summarize the release notes' was cancelled.");
            }
            return task();
        });
        var cancelEmitter = mock(AgentEmitter.class);

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var execution = threads.submit(() -> executor.execute(context, emitter));
            assertThat(sending.await(5, SECONDS)).isTrue();

            executor.cancel(context, cancelEmitter);

            execution.get(5, SECONDS);
        }
        verify(cancelEmitter).cancel();
        verify(emitter, never()).cancel();
        verify(emitter, never()).complete();
        verify(emitter, never()).fail(any(Message.class));
        verifyNoInteractions(errors);
    }

    @Test
    void cancel_shouldRecordNothing_whenTheCancelledDelegationFailsWithAnotherException() throws Exception {
        receiving(delegation(Map.of()));
        var sending = new CountDownLatch(1);
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenAnswer(_ -> {
            sending.countDown();
            try {
                new CountDownLatch(1).await(10, SECONDS);
            } catch (InterruptedException _) {
                throw new IllegalStateException("The connection was closed");
            }
            return task();
        });

        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var execution = threads.submit(() -> executor.execute(context, emitter));
            assertThat(sending.await(5, SECONDS)).isTrue();

            executor.cancel(context, mock(AgentEmitter.class));

            execution.get(5, SECONDS);
        }
        verify(emitter, never()).fail(any(Message.class));
        verifyNoInteractions(errors);
    }

    @Test
    void cancel_shouldLogAndRethrowAnError_whenTheCancelledDelegationEndsWithOne() {
        var error = new OutOfMemoryError("heap");
        receiving(delegation(Map.of()));
        var sending = new CountDownLatch(1);
        when(dispatcher.delegate(any(), anyString(), anyString(), any())).thenAnswer(_ -> {
            sending.countDown();
            try {
                new CountDownLatch(1).await(10, SECONDS);
            } catch (InterruptedException _) {
                throw error;
            }
            return task();
        });

        var logged = loggedMessagesOf(DelegationExecutor.class, () -> {
            try (var threads = newVirtualThreadPerTaskExecutor()) {
                var execution = threads.submit(() -> executor.execute(context, emitter));
                assertThat(sending.await(5, SECONDS)).isTrue();

                executor.cancel(context, mock(AgentEmitter.class));

                assertThatThrownBy(() -> execution.get(5, SECONDS)).isInstanceOf(ExecutionException.class).cause().isSameAs(error);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(logged).contains("Delegating the cancelled task 'Summarize the release notes' ended with an error");
        verify(emitter, never()).fail(any(Message.class));
        verifyNoInteractions(errors);
    }

    @Test
    void cardOf_shouldDescribeTheDelegationCapability_atTheDelegationUrl() {
        var config = new OrchestratorConfig(environment(Map.of("ORCHESTRATOR_URL", "http://orchestrator:8000",
                "ORCHESTRATOR_VERSION", "5.1.2")));

        AgentCard card = DelegationExecutor.cardOf(config);

        assertThat(card.name()).isEqualTo("QuAIA Orchestrator");
        assertThat(card.description()).isEqualTo(DelegationExecutor.CAPABILITY)
                .isEqualTo("Delegates a task to the registered agent whose capability fits it and returns that agent's artifacts.");
        assertThat(card.version()).isEqualTo("5.1.2");
        assertThat(card.defaultInputModes()).containsExactly("application/json");
        assertThat(card.defaultOutputModes()).containsExactly("application/json");
        assertThat(card.capabilities().streaming()).isTrue();
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("task_delegation");
            assertThat(skill.name()).isEqualTo("Task Delegation");
            assertThat(skill.description()).isEqualTo(DelegationExecutor.CAPABILITY);
            assertThat(skill.tags()).containsExactly("delegation", "routing");
        });
        assertThat(card.supportedInterfaces()).singleElement().satisfies(anInterface -> {
            assertThat(anInterface.protocolBinding()).isEqualTo("JSONRPC");
            assertThat(anInterface.url()).isEqualTo("http://orchestrator:8000/a2a/");
        });
    }

    private void delegatingTo(List<Artifact> artifacts) {
        receiving(delegation(Map.of()));
        var task = task();
        when(dispatcher.delegate(any(), eq(CAPABILITY), eq(CAPABILITY), any())).thenReturn(task);
        when(taskArtifacts.artifactsOf(task, CAPABILITY)).thenReturn(artifacts);
    }

    private void receiving(Part<?>... parts) {
        when(context.getMessage()).thenReturn(new Message(ROLE_USER, Arrays.asList(parts), "message-1", null, null, null, null, null));
    }

    private String failureReason() {
        var message = ArgumentCaptor.forClass(Message.class);
        verify(emitter).fail(message.capture());
        return ((TextPart) message.getValue().parts().getFirst()).text();
    }

    private static DataPart delegation(Map<String, Object> overrides) {
        var fields = new HashMap<String, Object>(Map.of("capability", CAPABILITY, "payload", TEST_CASE, "timeoutSeconds", 900));
        fields.putAll(overrides);
        return new DataPart(fields);
    }

    private static Artifact artifact(@Nullable String name, Part<?> part) {
        return new Artifact("artifact-%s".formatted(name), name, null, List.of(part), null, null);
    }

    private static DispatchedTask task() {
        return new DispatchedTask("task-1", "agent-1", mock(AgentCard.class), "remote-1", new TaskStatus(TASK_STATE_COMPLETED), List.of());
    }

    @Nested
    class RequestOfTests {

        @Test
        void requestOf_shouldReadTheCamelCaseRequest_besideTextParts() {
            var request = DelegationExecutor.requestOf(messageWith(new TextPart("ignored"), delegation(Map.of("timeoutSeconds", 12.5))));

            assertThat(request).isEqualTo(new DelegationRequest(CAPABILITY, TEST_CASE, 12.5, null));
        }

        @ParameterizedTest
        @CsvSource({"0", "2"})
        void requestOf_shouldRefuseAMessage_whoseDataPartsAreNotOne(int count) {
            var parts = new ArrayList<Part<?>>(List.of(new TextPart("A message carries at least one part.")));
            for (var index = 0; index < count; index++) {
                parts.add(delegation(Map.of()));
            }

            assertThatThrownBy(() -> DelegationExecutor.requestOf(messageWith(parts.toArray(Part<?>[]::new))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("The message must carry exactly one data part with the delegation request, but carries %d"
                            .formatted(count));
        }

        @Test
        void requestOf_shouldNameTheInvalidField_withoutEchoingThePayload() {
            assertThatThrownBy(() -> DelegationExecutor.requestOf(messageWith(delegation(Map.of("timeoutSeconds", -1)))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("The data part does not hold a delegation request: timeoutSeconds: must be greater than 0")
                    .hasMessageNotContaining("Order a lamp");
        }

        private static Message messageWith(Part<?>... parts) {
            return new Message(ROLE_USER, Arrays.asList(parts), "message-1", null, null, null, null, null);
        }
    }
}
