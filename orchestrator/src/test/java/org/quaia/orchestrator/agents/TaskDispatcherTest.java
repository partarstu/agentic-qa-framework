// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.javalin.http.HttpStatus;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenContext;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;
import org.quaia.orchestrator.agents.AgentRouter.Reservation;
import org.quaia.orchestrator.agents.TaskDispatcher.StreamedLogs;
import org.quaia.orchestrator.agents.TaskDispatcher.TaskTimeout;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.AgentLogParser;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.dashboard.StreamingHub;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentActivityEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.LogBatchEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.TaskDoneEvent;
import org.quaia.orchestrator.dashboard.TaskHistory;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_AGENT;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_SUBMITTED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.a2a.TaskEvents.textFile;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.OFFLINE;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;
import static org.quaia.core.a2a.AgentCardProducer.SUPERVISED_SKILL_TAG;
import static org.quaia.orchestrator.agents.TestAgentCards.card;
import static org.quaia.orchestrator.agents.TestAgentCards.cardBuilder;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.CANCELLED;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.COMPLETED;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.FAILED;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.RUNNING;

class TaskDispatcherTest {
    private static final String DESCRIPTION = "Execution of test case TC-1 (type: ui)";
    private static final String REMOTE_TASK_ID = "remote-1";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(500);

    private final AgentRegistry registry = new AgentRegistry();
    private final AgentRouter router = mock(AgentRouter.class);
    private final A2aAgentClient a2aClient = mock(A2aAgentClient.class);
    private final AgentStream stream = mock(AgentStream.class);
    private final TaskHistory history = mock(TaskHistory.class);
    private final StreamingHub hub = mock(StreamingHub.class);
    private final ErrorHistory errorHistory = mock(ErrorHistory.class);
    private final AgentRecovery recovery = mock(AgentRecovery.class);
    private final List<ErrorRecord> recordedErrors = new ArrayList<>();
    private final List<Duration> eventWaits = new ArrayList<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-16T10:00:00Z"));
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final OrchestratorConfig config = new OrchestratorConfig(environment(Map.of("AGENT_AUTH_TOKEN", "secret")));
    private final AgentCard agentCard = card("Executor", "http://agent-host:8001");
    private String agentId;
    private TaskDispatcher dispatcher;

    @BeforeEach
    void setUp() throws Exception {
        agentId = registry.registerOrRefresh("http://agent-host:8001", agentCard);
        doAnswer(invocation -> recordedErrors.add(invocation.getArgument(0))).when(errorHistory).add(any());
        var errors = new ErrorRecorder(errorHistory);
        dispatcher = new TaskDispatcher(router, registry, a2aClient, config, history, hub, errors,
                new TaskEnd(history, hub, registry, recovery, now::get), new TaskArtifacts(history, errors), now::get);
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> reserve(invocation.getArgument(1), Duration.ZERO));
        when(a2aClient.send(any(), any(), any())).thenReturn(stream);
        lenient().when(stream.follow(any(), any(), any())).thenCallRealMethod();
        logged.setContext(logger().getLoggerContext());
        logged.start();
        logger().addAppender(logged);
        logger().setLevel(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        logger().detachAppender(logged);
        logger().setLevel(null);
    }

    @Test
    void send_shouldReturnTheCompletedTaskAndFreeTheAgent_whenTheAgentCompletesIt() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        var task = dispatcher.sendText("input", DESCRIPTION, null);

        assertThat(task.status().state()).isEqualTo(TASK_STATE_COMPLETED);
        assertThat(task.remoteTaskId()).isEqualTo(REMOTE_TASK_ID);
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        verify(stream).close();
        verifyNoInteractions(recovery);
    }

    @Test
    void pinned_shouldSendTheTaskToTheGivenAgentWithoutRouting() throws Exception {
        when(router.reservePinned(eq(agentId), anyString())).thenAnswer(invocation -> reserve(invocation.getArgument(1), Duration.ZERO));
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        var task = dispatcher.sendText("input", DESCRIPTION, agentId);

        assertThat(task.agentId()).isEqualTo(agentId);
        verify(router, never()).reserveWaiting(anyString(), anyString(), any(Duration.class));
        verify(a2aClient).send(eq(agentCard), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"NOT_FOUND, Execution agent was not found.", "SERVICE_UNAVAILABLE, Execution agent is unavailable.",
            "CONFLICT, Execution agent is busy."})
    void pinned_shouldPassTheRefusalOnUnchanged_withoutTouchingTheAgentOrTheHistory(HttpStatus status, String message) {
        var refusal = new HttpFailure(status, message);
        when(router.reservePinned(eq(agentId), anyString())).thenThrow(refusal);

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, agentId)).isSameAs(refusal);
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        verifyNoInteractions(history, hub, a2aClient, recovery);
        assertThat(recordedErrors).isEmpty();
    }

    @Test
    void routingFailure_shouldPassTheStatusFailureOnUnchanged() {
        var noAgents = new HttpFailure(HttpStatus.NOT_FOUND, "Orchestrator has currently no registered agents.");
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class))).thenThrow(noAgents);

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isSameAs(noAgents);
        verifyNoInteractions(history, hub, a2aClient, recovery);
    }

    @Test
    void sharedTimeout_shouldLeaveTheTaskTheTimeTheWaitForAnAgentLeft() throws Exception {
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> reserve(invocation.getArgument(1), Duration.ofSeconds(3200)));
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        var task = dispatcher.delegate(userMessage("input"), DESCRIPTION, DESCRIPTION, Duration.ofSeconds(3300));

        assertThat(task.status().state()).isEqualTo(TASK_STATE_COMPLETED);
        verify(router).reserveWaiting(eq(DESCRIPTION), anyString(), eq(Duration.ofSeconds(3300)));
        assertThat(eventWaits).containsExactly(Duration.ofSeconds(100));
    }

    @Test
    void taskTimeout_shouldBoundTheWaitAndGiveTheTaskItsWholeLimitFromThePickup() throws Exception {
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> reserve(invocation.getArgument(1), Duration.ofSeconds(3200)));
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        var task = dispatcher.send(userMessage("input"), DESCRIPTION, null, new TaskTimeout(Duration.ofSeconds(3300), "Too slow."));

        assertThat(task.taskId()).isEqualTo(startedTaskId());
        verify(router).reserveWaiting(eq(DESCRIPTION), anyString(), eq(Duration.ofSeconds(3300)));
        assertThat(eventWaits).containsExactly(Duration.ofSeconds(3300));
    }

    @Test
    void taskTimeout_shouldFailWith504AndTheTimeoutsMessage_whenTheTaskRunsOutOfTime() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_WORKING, null)), () -> {
            throw new TimeoutException("timed out");
        });

        assertThatThrownBy(() -> dispatcher.send(userMessage("input"), DESCRIPTION, null, new TaskTimeout(Duration.ofSeconds(60),
                "Too slow.")))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT))
                .hasMessage("Too slow.");
        assertBrokenAndQueued(TASK_STUCK, REMOTE_TASK_ID);
        assertThat(recordedErrors).singleElement().satisfies(error -> {
            assertThat(error.message()).isEqualTo("Too slow.");
            assertThat(error.taskId()).isEqualTo(startedTaskId());
            assertThat(error.agentId()).isEqualTo(agentId);
        });
    }

    @Test
    void delegate_shouldRouteByTheCapability_andRecordTheTaskUnderTheTaskName() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        var task = dispatcher.delegate(userMessage("input"), DESCRIPTION, "Summarize the notes of release 1.2",
                Duration.ofSeconds(60));

        assertThat(task.status().state()).isEqualTo(TASK_STATE_COMPLETED);
        verify(router).reserveWaiting(eq(DESCRIPTION), anyString(), eq(Duration.ofSeconds(60)));
        var record = ArgumentCaptor.forClass(TaskRecord.class);
        verify(history).add(record.capture());
        assertThat(record.getValue().description()).isEqualTo("Summarize the notes of release 1.2");
    }

    @Test
    void sharedTimeout_shouldGiveTheWaitAndTheTaskEachTheTaskExecutionTimeout_withoutAGivenTimeout() throws Exception {
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> reserve(invocation.getArgument(1), Duration.ofSeconds(400)));
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        dispatcher.sendText("input", DESCRIPTION, null);

        verify(router).reserveWaiting(eq(DESCRIPTION), anyString(), eq(DEFAULT_TIMEOUT));
        assertThat(eventWaits).containsExactly(DEFAULT_TIMEOUT);
    }

    @Test
    void sharedTimeout_shouldGiveTheTaskOfASupervisedAgentTheSupervisedTimeout_withoutAGivenTimeout() throws Exception {
        var supervisedSkill = AgentSkill.builder().id("ui_test_execution_supervised").name("Supervised UI Test Execution")
                .description("Operator-attended").tags(List.of("qa", SUPERVISED_SKILL_TAG)).build();
        var supervisedCard = cardBuilder("Supervised executor", List.of(), List.of(new AgentInterface("JSONRPC", "http://ui-host:8001")))
                .skills(List.of(supervisedSkill))
                .build();
        var supervisedId = registry.registerOrRefresh("http://ui-host:8001", supervisedCard);
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class))).thenAnswer(invocation -> {
            registry.reserveTask(supervisedId, invocation.getArgument(1));
            return new Reservation(supervisedId, supervisedCard);
        });
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        dispatcher.sendText("input", DESCRIPTION, null);

        verify(router).reserveWaiting(eq(DESCRIPTION), anyString(), eq(DEFAULT_TIMEOUT));
        assertThat(eventWaits).containsExactly(Duration.ofSeconds(3300));
    }

    @ParameterizedTest
    @ValueSource(ints = {3300, 3301})
    void noTimeLeft_shouldFreeTheAgentAndFailWith503WithoutSendingTheTask(int waitSeconds) {
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> reserve(invocation.getArgument(1), Duration.ofSeconds(waitSeconds)));

        assertThatThrownBy(() -> dispatcher.delegate(userMessage("input"), DESCRIPTION, DESCRIPTION, Duration.ofSeconds(3300)))
                .isInstanceOfSatisfying(HttpFailure.class,
                        failure -> assertThat(failure.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE))
                .hasMessage("No time was left for task 'Execution of test case TC-1 (type: ui)' after waiting for an available agent.");
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        verifyNoInteractions(a2aClient, history, recovery);
        assertThat(recordedErrors).singleElement().satisfies(error -> assertThat(error.agentId()).isEqualTo(agentId));
    }

    @Test
    void resultNamesTheReservedAgent_whenRoutingChoseAnotherThanTheProposedOne() throws Exception {
        var otherCard = card("Other executor", "http://other-host:8001");
        var otherId = registry.registerOrRefresh("http://other-host:8001", otherCard);
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class))).thenAnswer(invocation -> {
            registry.reserveTask(otherId, invocation.getArgument(1));
            return new Reservation(otherId, otherCard);
        });
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        var task = dispatcher.sendText("input", DESCRIPTION, null);

        assertThat(task.agentId()).isEqualTo(otherId);
        assertThat(task.card()).isEqualTo(otherCard);
    }

    @Test
    void recordBeforeSend_shouldAddTheRunningTaskBeforeSendingTheMessageWithTheAgentsAuthHeader() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));
        var message = userMessage("input");

        dispatcher.send(message, DESCRIPTION, null, null);

        var order = inOrder(history, a2aClient);
        var record = ArgumentCaptor.forClass(TaskRecord.class);
        order.verify(history).add(record.capture());
        order.verify(a2aClient).send(agentCard, message, Map.of("Authorization", "Bearer secret"));
        assertThat(record.getValue()).isEqualTo(TaskRecord.started(record.getValue().taskId(), agentId, "Executor", DESCRIPTION, RUNNING,
                now.get()));
    }

    @Test
    void textMessage_shouldSendTheInputAsOneTextPartOfAUserMessage() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_COMPLETED, null)));

        dispatcher.sendText("{\"testCase\": {}}", DESCRIPTION, null);

        var message = ArgumentCaptor.forClass(Message.class);
        verify(a2aClient).send(eq(agentCard), message.capture(), any());
        assertThat(message.getValue().role()).isEqualTo(ROLE_USER);
        assertThat(message.getValue().messageId()).isNotBlank();
        assertThat(message.getValue().parts()).singleElement().isEqualTo(new TextPart("{\"testCase\": {}}"));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {"TASK_STATE_COMPLETED, COMPLETED, null", "TASK_STATE_FAILED, FAILED, the agent failed",
            "TASK_STATE_REJECTED, FAILED, the agent refused"})
    void terminalStatus_shouldEndTheTaskInTheHistoryAndOnTheDashboardAndFreeTheAgent(TaskState state, TaskStatus status,
                                                                                     @Nullable String reason) throws Exception {
        var result = textArtifact("agentExecutionResult", "{}");
        streamEvents(event(artifactUpdate(result, false)), event(statusUpdate(state, reason)));

        var task = dispatcher.sendText("input", DESCRIPTION, null);

        assertThat(task.artifacts()).containsExactly(result);
        var taskId = startedTaskId();
        verify(history).update(eq(taskId), eq(status), eq(now.get()), eq(reason));
        verify(history).clearCurrentActivity(taskId);
        var taskDone = new TaskDoneEvent(taskId, agentId, status, reason);
        verify(hub).publishGlobal(taskDone);
        verify(hub).publishAgent(agentId, taskDone);
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(messagesAt(Level.INFO)).contains("Task 'Execution of test case TC-1 (type: ui)' was completed with status '%s'."
                .formatted(state.name()));
        assertThat(eventAt(Level.INFO, "was completed").getMDCPropertyMap()).containsEntry("taskId", taskId)
                .containsEntry("agentId", agentId);
    }

    @Test
    void logsAndUsageBeforeTaskDone_shouldStoreTheLogsAndTheUsageBeforePublishingTheTasksEnd() throws Exception {
        var usage = """
                {"modelName": "m", "inputTokens": 3, "outputTokens": 2, "totalTokens": 5, "cacheReadTokens": 0, "requests": 1, \
                "toolCalls": 0, "costUsd": null, "operations": []}""";
        var usageArtifact = Artifact.builder().artifactId("agentUsage-id").name("agentUsage")
                .parts(List.of(textFile("application/json", "usage.json", usage))).build();
        var resultArtifact = Artifact.builder().artifactId("result-id").name("agentExecutionResult")
                .parts(List.of(new TextPart("{}"), textFile("text/plain", "execution_logs_tc-1.log", "line1\nline2"))).build();
        streamEvents(event(artifactUpdate(logChunk("line1\nline2"), true)), event(artifactUpdate(usageArtifact, false)),
                event(artifactUpdate(resultArtifact, false)), event(statusUpdate(TASK_STATE_COMPLETED, null)));

        var task = dispatcher.sendText("input", DESCRIPTION, null);

        var order = inOrder(history, hub);
        order.verify(history).updateLogs(anyString(), eq(List.of("line1\nline2")));
        order.verify(history).updateUsage(anyString(), any());
        order.verify(hub).publishGlobal(any(TaskDoneEvent.class));
        assertThat(task.artifacts()).extracting(Artifact::name).containsExactly("agentUsage", "agentExecutionResult");
    }

    @Test
    void activity_shouldSetTheTasksActivityAndPublishItGloballyOnly_whenAWorkingStatusCarriesText() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_WORKING, "Executing step 2")), event(statusUpdate(TASK_STATE_WORKING, null)),
                event(statusUpdate(TASK_STATE_COMPLETED, null)));

        dispatcher.sendText("input", DESCRIPTION, null);

        var taskId = startedTaskId();
        verify(history).setCurrentActivity(taskId, "Executing step 2");
        verify(hub).publishGlobal(new AgentActivityEvent(taskId, agentId, "Executing step 2"));
        verify(hub, never()).publishAgent(anyString(), any(AgentActivityEvent.class));
    }

    @Test
    void activity_shouldOnlyLogAtDebug_whenAnotherStateArrives() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_SUBMITTED, "queued")), event(statusUpdate(TASK_STATE_COMPLETED, null)));

        dispatcher.sendText("input", DESCRIPTION, null);

        assertThat(messagesAt(Level.DEBUG)).contains("Task for Execution of test case TC-1 (type: ui) is in 'TASK_STATE_SUBMITTED' state.");
        verify(history, never()).setCurrentActivity(anyString(), anyString());
        verify(hub, never()).publishGlobal(any(AgentActivityEvent.class));
    }

    @Test
    void messageLogged_shouldLogTheAgentsMessageInTheTasksContext() throws Exception {
        var message = Message.builder().role(ROLE_AGENT).messageId("m-1").parts(new TextPart("hello")).build();
        streamEvents(event(new MessageEvent(message)), event(statusUpdate(TASK_STATE_COMPLETED, null)));

        dispatcher.sendText("input", DESCRIPTION, null);

        var logLine = eventAt(Level.INFO, "Received a message");
        assertThat(logLine.getFormattedMessage())
                .isEqualTo("Received a message from agent in the scope of the task 'Execution of test case TC-1 (type: ui)': hello");
        assertThat(logLine.getMDCPropertyMap()).containsEntry("taskId", startedTaskId()).containsEntry("agentId", agentId);
    }

    @Test
    void taskEventIgnored_shouldGoOnWithTheStream_whenTheAgentAnswersWithATask() throws Exception {
        streamEvents(event(new TaskEvent(remoteTask(TASK_STATE_WORKING))), event(statusUpdate(TASK_STATE_COMPLETED, null)));

        assertThat(dispatcher.sendText("input", DESCRIPTION, null).status().state()).isEqualTo(TASK_STATE_COMPLETED);
        verify(history, never()).setCurrentActivity(anyString(), anyString());
    }

    @Test
    void taskEventIgnored_shouldEndTheStreamEarly_whenOnlyTaskEventsArrive() throws Exception {
        streamEvents(event(new TaskEvent(remoteTask(TASK_STATE_COMPLETED))));

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null))
                .hasMessage("Task 'Execution of test case TC-1 (type: ui)' iterator finished before completion.");
    }

    @Test
    void streamEndsEarly_shouldFailTheTaskAndFreeTheAgentWithoutBreakingIt() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_WORKING, null)));

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null))
                .isInstanceOfSatisfying(HttpFailure.class,
                        failure -> assertThat(failure.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR))
                .hasMessage("Task 'Execution of test case TC-1 (type: ui)' iterator finished before completion.");
        var taskId = startedTaskId();
        verify(history).update(taskId, FAILED, now.get(), "Iterator finished before completion");
        verify(hub).publishAgent(agentId, new TaskDoneEvent(taskId, agentId, FAILED, "Iterator finished before completion"));
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        verifyNoInteractions(recovery);
        assertThat(recordedErrors).singleElement().satisfies(error -> assertThat(error.taskId()).isEqualTo(taskId));
        verify(stream).close();
    }

    @Test
    void timeout_shouldFailTheTaskBreakTheAgentWithItsStuckTaskAndFailWith504() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_WORKING, null)), () -> {
            throw new TimeoutException("timed out");
        });

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> {
                    assertThat(failure.status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                    assertThat(failure.getCause()).isInstanceOf(TimeoutException.class);
                })
                .hasMessage("""
                        Task 'Execution of test case TC-1 (type: ui)' timed out while waiting for completion on agent host \
                        'agent-host'.""");
        var taskId = startedTaskId();
        verify(history).update(taskId, FAILED, now.get(), "Task timed out");
        assertBrokenAndQueued(TASK_STUCK, REMOTE_TASK_ID);
        assertThat(eventAt(Level.ERROR, "Task 'Execution").getMDCPropertyMap()).containsEntry("taskId", taskId)
                .containsEntry("agentId", agentId);
        assertThat(recordedErrors).singleElement().satisfies(error -> assertThat(error.agentId()).isEqualTo(agentId));
    }

    @Test
    void timeout_shouldNameNoStuckTask_whenNoStatusArrivedBeforeIt() throws Exception {
        streamEvents(() -> {
            throw new TimeoutException("timed out");
        });

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isInstanceOf(HttpFailure.class);
        assertBrokenAndQueued(TASK_STUCK, null);
    }

    @Test
    void deadlineBetweenEvents_shouldFailTheTaskBreakTheAgentWithoutAStuckTaskAndFailWith504() throws Exception {
        streamEvents(() -> {
            now.updateAndGet(time -> time.plus(Duration.ofSeconds(11)));
            return Optional.of(statusUpdate(TASK_STATE_WORKING, null));
        });

        assertThatThrownBy(() -> dispatcher.delegate(userMessage("input"), DESCRIPTION, DESCRIPTION, Duration.ofSeconds(10)))
                .isInstanceOfSatisfying(HttpFailure.class,
                        failure -> assertThat(failure.status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT))
                .hasMessage("Task for Execution of test case TC-1 (type: ui) wasn't complete within timeout on agent host 'agent-host'.");
        var taskId = startedTaskId();
        verify(history).update(taskId, FAILED, now.get(), "Timeout waiting for completion");
        assertBrokenAndQueued(TASK_STUCK, null);
        assertThat(eventWaits).containsExactly(Duration.ofSeconds(10));
    }

    @Test
    void cancelled_shouldRecordTheCancelEndTheTaskBreakTheAgentAndRethrow_whenTheWaitForAnEventIsInterrupted() throws Exception {
        streamEvents(event(statusUpdate(TASK_STATE_WORKING, null)), () -> {
            throw new InterruptedException();
        });

        try {
            assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isInstanceOf(CancellationException.class);
        } finally {
            assertThat(Thread.interrupted()).isTrue();
        }
        var taskId = startedTaskId();
        assertThat(recordedErrors).singleElement().satisfies(error -> {
            assertThat(error.message()).isEqualTo("Task 'Execution of test case TC-1 (type: ui)' was cancelled.");
            assertThat(List.of(error.taskId(), error.agentId())).containsExactly(taskId, agentId);
        });
        verify(history).update(taskId, CANCELLED, now.get(), "Task was cancelled");
        assertBrokenAndQueued(TASK_STUCK, REMOTE_TASK_ID);
    }

    @Test
    void cancelled_shouldKeepTheInterruptAndEndTheTask_whenTheDispatchingThreadIsCancelled() throws Exception {
        var waiting = new CountDownLatch(1);
        when(stream.next(any())).thenAnswer(_ -> {
            waiting.countDown();
            new CountDownLatch(1).await();
            return Optional.empty();
        });
        var thrown = new AtomicReference<Throwable>();
        var keptInterrupt = new AtomicBoolean();

        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var dispatch = executor.submit(() -> {
                try {
                    dispatcher.sendText("input", DESCRIPTION, null);
                } catch (RuntimeException e) {
                    thrown.set(e);
                    keptInterrupt.set(Thread.currentThread().isInterrupted());
                }
            });
            assertThat(waiting.await(5, SECONDS)).isTrue();
            dispatch.cancel(true);
        }

        assertThat(thrown.get()).isInstanceOf(CancellationException.class);
        assertThat(keptInterrupt).isTrue();
        var taskId = startedTaskId();
        verify(history).update(taskId, CANCELLED, now.get(), "Task was cancelled");
        assertBrokenAndQueued(TASK_STUCK, null);
        verify(stream).close();
    }

    @Test
    void cancelled_shouldOnlyRethrow_whenTheWaitForAnAgentIsCancelled() {
        var cancellation = new CancellationException("The routing was cancelled");
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class))).thenThrow(cancellation);

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isSameAs(cancellation);
        verifyNoInteractions(history, hub, recovery);
        assertThat(recordedErrors).isEmpty();
    }

    @Test
    void communicationFailure_shouldFailTheTaskMarkTheAgentOfflineAndRethrowTheFailure() throws Exception {
        var failure = new IllegalStateException("connection refused");
        when(a2aClient.send(any(), any(), any())).thenThrow(failure);

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isSameAs(failure);
        var taskId = startedTaskId();
        verify(history).update(taskId, FAILED, now.get(), "connection refused");
        assertBrokenAndQueued(OFFLINE, null);
        var logLine = eventAt(Level.ERROR, "Error communicating");
        assertThat(logLine.getFormattedMessage()).isEqualTo("Error communicating with agent %s on host 'agent-host'.".formatted(agentId));
        assertThat(logLine.getThrowableProxy().getMessage()).isEqualTo("connection refused");
        assertThat(logLine.getMDCPropertyMap()).containsEntry("taskId", taskId).containsEntry("agentId", agentId);
        assertThat(recordedErrors).isEmpty();
    }

    @Test
    void communicationFailure_shouldDoTheBookkeepingAndRethrowAnErrorUnchanged() throws Exception {
        var error = new OutOfMemoryError("stream buffer");
        when(stream.next(any())).thenThrow(error);

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isSameAs(error);
        var taskId = startedTaskId();
        verify(history).update(taskId, FAILED, now.get(), "stream buffer");
        assertBrokenAndQueued(OFFLINE, null);
    }

    @Test
    void communicationFailure_shouldKeepTheFailure_whenEndingTheTaskFailsToo() throws Exception {
        var failure = new IllegalStateException("connection refused");
        when(a2aClient.send(any(), any(), any())).thenThrow(failure);
        var historyFailure = new IllegalStateException("history down");
        doThrow(historyFailure).when(history).update(anyString(), any(), any(), any());

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isSameAs(failure);
        assertThat(failure.getSuppressed()).containsExactly(historyFailure);
        assertBrokenAndQueued(OFFLINE, null);
    }

    @Test
    void failureBeforeReservation_shouldLogTheFailureWithoutAnAgentAndRethrowWithoutChangingTheRegistryOrQueuingARecovery() {
        var failure = new IllegalStateException("the routing model failed");
        when(router.reserveWaiting(eq(DESCRIPTION), anyString(), any(Duration.class))).thenThrow(failure);

        assertThatThrownBy(() -> dispatcher.sendText("input", DESCRIPTION, null)).isSameAs(failure);
        assertThat(eventAt(Level.ERROR, "Error communicating").getFormattedMessage())
                .isEqualTo("Error communicating with an agent on host 'unknown'.");
        verifyNoInteractions(recovery);
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        verifyNoInteractions(history, hub);
    }

    @Nested
    class StreamedLogsTests {
        private static final String TASK_ID = "task-1";
        private static final String AGENT_ID = "agent-1";

        private StreamedLogs logs;

        @BeforeEach
        void setUpLogs() {
            logs = new StreamedLogs(history, hub, TASK_ID, AGENT_ID);
        }

        @Test
        void accept_shouldAppendTheChunksLinesAndPublishTheirEntriesToTheAgent_whenALogChunkArrives() {
            logs.accept(update(logChunk("logs", "logs-123", "earlier 1\nearlier 2\nearlier 3"), false));

            var kept = logs.accept(update(logChunk("logs", "logs-123", "line1\nline2"), false));

            assertThat(kept).isEmpty();
            verify(history).appendLogBatch(TASK_ID, List.of("line1", "line2"));
            assertThat(publishedBatches().getLast().entries())
                    .extracting(LogEntry::id, LogEntry::message, LogEntry::taskId, LogEntry::agentId)
                    .containsExactly(tuple("task-1:4", "line1", TASK_ID, AGENT_ID), tuple("task-1:5", "line2", TASK_ID, AGENT_ID));
        }

        @Test
        void accept_shouldForwardTheLinesButKeepNoArtifact_whenTheLastChunkArrives() {
            logs.accept(update(logChunk("logs", "logs-123", "line1\n"), false));

            var kept = logs.accept(update(logChunk("logs", "logs-123", "line2"), true));

            assertThat(kept).isEmpty();
            verify(history).appendLogBatch(TASK_ID, List.of("line1"));
            verify(history).appendLogBatch(TASK_ID, List.of("line2"));
        }

        @Test
        void accept_shouldKeepNoArtifact_whenTheLastChunkEndsAStreamWithoutLines() {
            assertThat(logs.accept(update(logChunk("logs", "logs-123", ""), true))).isEmpty();
            verifyNoInteractions(history, hub);
        }

        @Test
        void accept_shouldAppendBlankLinesButPublishNoBatch_whenAChunkHoldsOnlyBlankLines() {
            logs.accept(update(logChunk("logs", "logs-123", "\n  \n"), false));

            verify(history).appendLogBatch(TASK_ID, List.of("", "  "));
            verify(hub, never()).publishAgent(anyString(), any());
        }

        @Test
        void accept_shouldNumberTheEntriesAcrossChunks_asAPageOfTheWholeLogNumbersThem() {
            logs.accept(update(logChunk("logs", "logs-123", "first\n\nsecond"), false));
            logs.accept(update(logChunk("logs", "logs-123", " \nthird"), false));

            var allLines = List.of("first", "", "second", " ", "third");
            verify(history, times(2)).appendLogBatch(anyString(), anyList());
            var streamedIds = publishedBatches().stream().flatMap(batch -> batch.entries().stream()).map(LogEntry::id).toList();
            var pageIds = AgentLogParser.parse(allLines, TASK_ID, AGENT_ID, 0).stream().map(LogEntry::id).toList();
            assertThat(streamedIds).isEqualTo(pageIds).containsExactly("task-1:1", "task-1:2", "task-1:3");
        }

        @Test
        void accept_shouldKeepAnyOtherArtifactAsItIs() {
            var result = artifact("agentExecutionResult", "result-1", new TextPart("{\"result\": \"ok\"}"));

            assertThat(logs.accept(update(result, true))).contains(result);
            verifyNoInteractions(history, hub);
        }

        @Test
        void accept_shouldFollowTheLogStreamById_whenALaterChunkCarriesAnotherName() {
            logs.accept(update(logChunk("logs", "stream-7", "first"), false));
            var nextChunk = artifact("renamed", "stream-7", new TextPart("not a file"), textFile("text/plain", "chunk.log", "ignored"));

            var kept = logs.accept(update(nextChunk, true));

            verify(history).appendLogBatch(TASK_ID, List.of("first"));
            verify(history).appendLogBatch(TASK_ID, List.of("ignored"));
            assertThat(kept).isEmpty();
        }

        @Test
        void accept_shouldKeepAnArtifactAsItIs_whenItIsNotTheLogStream() {
            var mixed = artifact("report", "report-1", textFile("text/plain", "notes.txt", "notes"), new TextPart("summary"));
            var otherFiles = artifact("screens", "screens-1", textFile("image/png", "shot.png", "png"));
            var plainTextFiles = artifact("notes", "notes-1", textFile("text/plain", "notes.txt", "notes"));

            assertThat(List.of(logs.accept(update(mixed, false)), logs.accept(update(otherFiles, false)),
                    logs.accept(update(plainTextFiles, false))))
                    .containsExactly(Optional.of(mixed), Optional.of(otherFiles), Optional.of(plainTextFiles));
            verifyNoInteractions(history, hub);
        }

        @Test
        void accept_shouldReplaceInvalidUtf8AndSplitAtEveryLineSeparator() {
            var invalid = new FilePart(new FileWithBytes("text/plain", "chunk.log", new byte[]{'o', 'k', ' ', (byte) 0xff, ' ', 'e', 'n',
                    'd', (byte) 0xe2, (byte) 0x82}));
            var separated = textFile("text/plain", "chunk.log", "a b\u001cc\r\nd\re\u0085f\n");

            logs.accept(update(artifact("logs", "logs-1", invalid, separated), false));

            verify(history).appendLogBatch(TASK_ID, List.of("ok � end�", "a", "b", "c", "d", "e", "f"));
        }

        private List<LogBatchEvent> publishedBatches() {
            var events = ArgumentCaptor.forClass(DashboardEvent.class);
            verify(hub, atLeastOnce()).publishAgent(eq(AGENT_ID), events.capture());
            return events.getAllValues().stream().map(LogBatchEvent.class::cast).toList();
        }

        private static TaskArtifactUpdateEvent update(Artifact artifact, @Nullable Boolean lastChunk) {
            return new TaskArtifactUpdateEvent(TASK_ID, artifact, "ctx-1", false, lastChunk, null);
        }

        private static Artifact logChunk(String name, String artifactId, String text) {
            return artifact(name, artifactId, textFile("text/plain", "chunk.log", text));
        }

        private static Artifact artifact(String name, String artifactId, Part<?>... parts) {
            return Artifact.builder().artifactId(artifactId).name(name).parts(List.of(parts)).build();
        }
    }

    private Reservation reserve(String taskId, Duration wait) {
        now.updateAndGet(time -> time.plus(wait));
        registry.reserveTask(agentId, taskId);
        return new Reservation(agentId, agentCard);
    }

    private void streamEvents(StreamStep... steps) throws Exception {
        var remaining = new ArrayDeque<>(List.of(steps));
        when(stream.next(any())).thenAnswer(invocation -> {
            eventWaits.add(invocation.getArgument(0));
            var step = remaining.poll();
            return step == null ? Optional.empty() : step.next();
        });
    }

    private void assertBrokenAndQueued(BrokenReason reason, @Nullable String stuckTaskId) {
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new BrokenContext(reason, stuckTaskId));
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        verify(recovery).enqueue(agentId);
    }

    private String startedTaskId() {
        var record = ArgumentCaptor.forClass(TaskRecord.class);
        verify(history).add(record.capture());
        return record.getValue().taskId();
    }

    private List<String> messagesAt(Level level) {
        return logged.list.stream().filter(event -> event.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private ILoggingEvent eventAt(Level level, String messagePart) {
        return logged.list.stream()
                .filter(event -> event.getLevel() == level && event.getFormattedMessage().contains(messagePart))
                .findFirst()
                .orElseThrow();
    }

    private static StreamStep event(ClientEvent event) {
        return () -> Optional.of(event);
    }

    private static ClientEvent statusUpdate(TaskState state, @Nullable String text) {
        var message = text == null
                ? null
                : Message.builder().role(ROLE_AGENT).messageId("status-message").parts(new TextPart(text)).build();
        var status = new org.a2aproject.sdk.spec.TaskStatus(state, message, null);
        return new TaskUpdateEvent(remoteTask(state), new TaskStatusUpdateEvent(REMOTE_TASK_ID, status, "ctx-1", null));
    }

    private static ClientEvent artifactUpdate(Artifact artifact, boolean isLastChunk) {
        return new TaskUpdateEvent(remoteTask(TASK_STATE_WORKING), new TaskArtifactUpdateEvent(REMOTE_TASK_ID, artifact, "ctx-1", false,
                isLastChunk, null));
    }

    private static Task remoteTask(TaskState state) {
        return Task.builder().id(REMOTE_TASK_ID).contextId("ctx-1").status(new org.a2aproject.sdk.spec.TaskStatus(state)).build();
    }

    private static Artifact textArtifact(String name, String text) {
        return Artifact.builder().artifactId("%s-id".formatted(name)).name(name).parts(List.of(new TextPart(text))).build();
    }

    private static Artifact logChunk(String text) {
        return Artifact.builder().artifactId("logs-id").name("logs").parts(List.of(textFile("text/plain", "chunk.log", text))).build();
    }

    private static Message userMessage(String text) {
        return Message.builder().role(ROLE_USER).messageId("message-1").parts(new TextPart(text)).build();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(TaskDispatcher.class);
    }

    @FunctionalInterface
    private interface StreamStep {
        Optional<ClientEvent> next() throws Exception;
    }
}
