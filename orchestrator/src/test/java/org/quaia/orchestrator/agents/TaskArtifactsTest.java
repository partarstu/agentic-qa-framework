// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.dto.TestCaseDesignResult;
import org.quaia.orchestrator.agents.TaskArtifacts.AgentReply;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.dashboard.TaskHistory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_AGENT;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_REJECTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.quaia.core.a2a.TaskEvents.textFile;
import static org.quaia.orchestrator.agents.TestAgentCards.card;

class TaskArtifactsTest {
    private static final String TASK = "test task";

    private final TaskHistory history = mock(TaskHistory.class);
    private final ErrorHistory errorHistory = mock(ErrorHistory.class);
    private final List<ErrorRecord> recordedErrors = new ArrayList<>();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private TaskArtifacts taskArtifacts;

    @BeforeEach
    void setUp() {
        doAnswer(invocation -> recordedErrors.add(invocation.getArgument(0))).when(errorHistory).add(any());
        taskArtifacts = new TaskArtifacts(history, new ErrorRecorder(errorHistory));
        logged.start();
        logger().addAppender(logged);
    }

    @AfterEach
    void tearDown() {
        logger().detachAppender(logged);
    }

    @Nested
    class ArtifactsOf {
        @Test
        void artifactsOf_shouldReturnTheArtifacts_whenTheTaskCompleted() {
            var artifacts = List.of(textArtifact("result", "done"));

            assertThat(taskArtifacts.artifactsOf(task(new TaskStatus(TASK_STATE_COMPLETED), artifacts), TASK)).isEqualTo(artifacts);
        }

        @Test
        void artifactsOf_shouldFailWith500NamingTheStateAndTheRootCause_whenTheTaskDidNotComplete() {
            var failed = new TaskStatus(TASK_STATE_FAILED, agentMessage("boom"), null);

            assertFailure(() -> taskArtifacts.artifactsOf(task(failed, List.of(textArtifact("result", "x"))), TASK),
                    "Task for test task has an unexpected status 'TASK_STATE_FAILED'. Root cause: boom");
        }

        @Test
        void artifactsOf_shouldNameAnEmptyRootCause_whenTheStatusCarriesNoMessage() {
            assertFailure(() -> taskArtifacts.artifactsOf(task(new TaskStatus(TASK_STATE_REJECTED), List.of()), TASK),
                    "Task for test task has an unexpected status 'TASK_STATE_REJECTED'. Root cause: ");
        }

        @Test
        void artifactsOf_shouldFailWith500_whenTheAgentReturnedNoArtifact() {
            assertFailure(() -> taskArtifacts.artifactsOf(task(new TaskStatus(TASK_STATE_COMPLETED), List.of()), TASK),
                    "Received no execution results from the agent after it executed test task.");
        }
    }

    @Nested
    class RequireCompleted {
        @Test
        void requireCompleted_shouldPass_whenTheTaskCompletedWithoutArtifacts() {
            assertThatCode(() -> taskArtifacts.requireCompleted(task(new TaskStatus(TASK_STATE_COMPLETED), List.of()), TASK))
                    .doesNotThrowAnyException();
            assertThat(recordedErrors).isEmpty();
        }

        @Test
        void requireCompleted_shouldFailWith500NamingTheStateAndTheRootCause_whenTheTaskDidNotComplete() {
            var canceled = new TaskStatus(TASK_STATE_CANCELED, agentMessage("stopped by the user"), null);

            assertFailure(() -> taskArtifacts.requireCompleted(task(canceled, List.of(textArtifact("result", "x"))), TASK),
                    "Task for test task has an unexpected status 'TASK_STATE_CANCELED'. Root cause: stopped by the user");
        }
    }

    @Nested
    class TextsOf {
        @Test
        void textsOf_shouldReturnTheTextsOfEveryPartAndArtifactInTheirOrder() {
            var artifacts = List.of(artifact("first", new TextPart("a"), new TextPart("b")), artifact("second", new TextPart("c")));

            assertThat(taskArtifacts.textsOf(artifacts, TASK, true)).containsExactly("a", "b", "c");
        }

        @Test
        void textsOf_shouldLeaveOutTheUsageReportFilesAndEmptyTexts_butKeepBlankOnesAndEveryOtherArtifactsTexts() {
            var artifacts = List.of(artifact("token_usage", new TextPart("[]")), artifact("agentUsage", new TextPart("{}")),
                    artifact("mixed", new TextPart("text"), textFile("text/plain", "notes.md", "file")),
                    artifact("blank", new TextPart(""), new TextPart("   ")));

            assertThat(taskArtifacts.textsOf(artifacts, TASK, true)).containsExactly("[]", "text", "   ");
        }

        @Test
        void textsOf_shouldFailWith500_whenATextIsRequiredAndThereIsNone() {
            var fileOnly = List.of(artifact("files", textFile("text/plain", "notes.md", "file")));

            assertFailure(() -> taskArtifacts.textsOf(fileOnly, TASK, true),
                    "Received no text results from the agent after it executed test task.");
            assertFailure(() -> taskArtifacts.textsOf(List.of(), TASK, true),
                    "Received no text results from the agent after it executed test task.");
        }

        @Test
        void textsOf_shouldBeEmpty_whenNoTextIsRequiredAndThereIsNone() {
            var fileOnly = List.of(artifact("files", textFile("text/plain", "notes.md", "file")));

            assertThat(taskArtifacts.textsOf(fileOnly, TASK, false)).isEmpty();
            assertThat(taskArtifacts.textsOf(List.of(), TASK, false)).isEmpty();
            assertThat(recordedErrors).isEmpty();
        }
    }

    @Nested
    class ReplyOf {
        @Test
        void replyOf_shouldReadTheTextAsTheType_ignoringFieldsTheTypeLacks() {
            var text = "{\"name\": \"test\", \"value\": 42, \"extra_field\": \"x\"}";

            var reply = taskArtifacts.replyOf(List.of(textArtifact("result", text)), TASK, SampleModel.class);

            assertThat(reply).isEqualTo(new AgentReply.Result<>(new SampleModel("test", 42)));
        }

        @Test
        void replyOf_shouldReadTheAgentsResultRecords() {
            var incident = taskArtifacts.replyOf(List.of(textArtifact("result",
                    "{\"incidentId\": 12345, \"incidentKey\": \"BUG-123\", \"duplicates\": []}")), TASK, IncidentCreationResult.class);
            var design = taskArtifacts.replyOf(List.of(textArtifact("result",
                    "{\"testCaseKeys\": [\"TC-001\"], \"iterations\": 2, \"stopReason\": \"converged\"}")), TASK,
                    TestCaseDesignResult.class);

            assertThat(incident).isEqualTo(new AgentReply.Result<>(new IncidentCreationResult(null, 12345L, "BUG-123", List.of())));
            assertThat(design).isEqualTo(new AgentReply.Result<>(new TestCaseDesignResult(null, List.of("TC-001"), 2,
                    DesignStopReason.CONVERGED, List.of())));
        }

        @Test
        void replyOf_shouldReturnTheExecutionError_beforeTryingTheType() {
            var reply = taskArtifacts.replyOf(List.of(textArtifact("result",
                    "{\"errorMessage\": \"Error: Connection failed\\nDetails: timeout after 30s\", \"name\": \"n\", \"value\": 1}")),
                    TASK, SampleModel.class);

            assertThat(reply).isEqualTo(new AgentReply.Failure<SampleModel>(
                    new AgentExecutionError("Error: Connection failed\nDetails: timeout after 30s")));
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo(
                        "Agent returned an execution error for task 'test task': Error: Connection failed\nDetails: timeout after 30s");
            });
        }

        @Test
        void replyOf_shouldReadTheTextAsTheType_whenItsErrorMessageIsNoText() {
            assertFailure(() -> taskArtifacts.replyOf(List.of(textArtifact("result", "{\"errorMessage\": 5}")), TASK, SampleModel.class),
                    "Failed to parse agent response for task 'test task' as SampleModel. Content was: {\"errorMessage\": 5}. Error: ",
                    true);
        }

        @Test
        void replyOf_shouldFailWith500_whenThereIsNotExactlyOneText() {
            assertFailure(() -> taskArtifacts.replyOf(List.of(artifact("result", new TextPart("part1"), new TextPart("part2"))), TASK,
                    SampleModel.class), "Expected exactly one text artifact for model parsing in task 'test task', but received 2.");
            assertFailure(() -> taskArtifacts.replyOf(List.of(artifact("files", textFile("text/plain", "a.md", "a"))), TASK,
                    SampleModel.class), "Received no text results from the agent after it executed test task.");
            assertFailure(() -> taskArtifacts.replyOf(List.of(), TASK, SampleModel.class),
                    "Received no text results from the agent after it executed test task.");
        }

        @Test
        void replyOf_shouldFailWith500NamingTheTypeAndTheContent_whenTheTextIsNotOfTheType() {
            assertFailure(() -> taskArtifacts.replyOf(List.of(textArtifact("result", "not valid json")), TASK, SampleModel.class),
                    "Failed to parse agent response for task 'test task' as SampleModel. Content was: not valid json. Error: ", true);
            assertFailure(() -> taskArtifacts.replyOf(List.of(textArtifact("result", "{\"wrong_field\": \"value\"}")), TASK,
                    SampleModel.class), """
                    Failed to parse agent response for task 'test task' as SampleModel. Content was: {"wrong_field": "value"}. \
                    Error: """, true);
        }

        @Test
        void replyOf_shouldFailWith500_whenTheTextIsTheJsonNull() {
            assertFailure(() -> taskArtifacts.replyOf(List.of(textArtifact("result", "null")), TASK, SampleModel.class),
                    "Failed to parse agent response for task 'test task' as SampleModel. Content was: null. Error: ", true);
        }

        @Test
        void replyOf_shouldShowTheFirst500CharactersOfALongText_markedAsCut() {
            var longText = "x".repeat(1000);

            assertThatThrownBy(() -> taskArtifacts.replyOf(List.of(textArtifact("result", longText)), TASK, SampleModel.class))
                    .hasMessageStartingWith("""
                            Failed to parse agent response for task 'test task' as SampleModel. Content was: %s.... Error:"""
                            .formatted("x".repeat(500)));
            assertThatThrownBy(() -> taskArtifacts.replyOf(List.of(textArtifact("result", "\uD83D\uDE00".repeat(501))), TASK,
                    SampleModel.class)).hasMessageContaining("Content was: %s.... Error".formatted("\uD83D\uDE00".repeat(500)));
            assertThatThrownBy(() -> taskArtifacts.replyOf(List.of(textArtifact("result", "y".repeat(500))), TASK, SampleModel.class))
                    .hasMessageContaining("Content was: %s. Error".formatted("y".repeat(500)));
        }
    }

    @Test
    void filesOf_shouldReturnTheInlineFilesOfEveryArtifactButTheUsageFile() {
        var artifacts = List.of(
                artifact("agentExecutionResult", new TextPart("{}"), textFile("text/plain", "execution_logs_login.log", "log")),
                artifact("agentUsage", textFile("application/json", "usage.json", "{}")),
                artifact("token_usage", textFile("application/json", "records.json", "[]")),
                artifact("screens", new FilePart(new FileWithBytes("image/png", "shot.png", new byte[]{1, 2}))));

        assertThat(TaskArtifacts.filesOf(artifacts)).containsExactly(
                new FileArtifact("execution_logs_login.log", "log".getBytes(UTF_8), "text/plain"),
                new FileArtifact("records.json", "[]".getBytes(UTF_8), "application/json"),
                new FileArtifact("shot.png", new byte[]{1, 2}, "image/png"));
    }

    @Nested
    class KeepExecutionLogs {
        @Test
        void keepExecutionLogs_shouldReplaceTheStreamedLinesByTheReturnedLogFiles() {
            var artifacts = List.of(artifact("logs", textFile("text/plain", "execution_logs_login.log", "line1\nline2")),
                    artifact("result", new TextPart("{}"), textFile("text/plain", "agent_logs.txt", "more")));

            taskArtifacts.keepExecutionLogs(task(new TaskStatus(TASK_STATE_COMPLETED), artifacts), "task-1");

            verify(history).updateLogs("task-1", List.of("line1\nline2", "more"));
        }

        @Test
        void keepExecutionLogs_shouldKeepTheStreamedLines_whenTheAgentReturnedNoLogFile() {
            taskArtifacts.keepExecutionLogs(task(new TaskStatus(TASK_STATE_COMPLETED), List.of(textArtifact("result", "{}"))), "task-1");

            verify(history, never()).updateLogs(anyString(), anyList());
        }

        @Test
        void keepExecutionLogs_shouldOnlyWarn_whenTheLogsCannotBeStored() {
            doThrow(new IllegalStateException("store down")).when(history).updateLogs(anyString(), anyList());
            var artifacts = List.of(artifact("logs", textFile("text/plain", "execution_logs_login.log", "line")));

            taskArtifacts.keepExecutionLogs(task(new TaskStatus(TASK_STATE_COMPLETED), artifacts), "task-1");

            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo("Failed to extract logs for task task-1: store down");
            });
        }

        @Test
        void keepExecutionLogs_shouldThrowTheCancellation_whenTheThreadIsInterrupted() {
            doThrow(new IllegalStateException("interrupted write")).when(history).updateLogs(anyString(), anyList());
            var artifacts = List.of(artifact("logs", textFile("text/plain", "execution_logs_login.log", "line")));
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> taskArtifacts.keepExecutionLogs(task(new TaskStatus(TASK_STATE_COMPLETED), artifacts), "task-1"))
                        .isInstanceOf(CancellationException.class);
                assertThat(logged.list).isEmpty();
            } finally {
                assertThat(Thread.interrupted()).isTrue();
            }
        }
    }

    @Nested
    class KeepUsage {
        @Test
        void keepUsage_shouldStoreAndLogTheUsageFileOfAnAgentWithSeveralOperations() {
            var usageFile = """
                    {"modelName": "gemini-3.5-flash", "inputTokens": 42, "outputTokens": 18, "totalTokens": 60, \
                    "cacheReadTokens": 0, "requests": 2, "toolCalls": 0, "costUsd": 0.0001, "operations": [%s, %s]}"""
                    .formatted(operationUsage("summarize_sections", 35, 15), operationUsage("summarize_release", 7, 3));
            var artifacts = List.of(textArtifact("agentExecutionResult", "result"), usageArtifact(usageFile));

            taskArtifacts.keepUsage(task(new TaskStatus(TASK_STATE_COMPLETED), artifacts), "task-1");

            var usage = storedUsage();
            assertThat(List.of(usage.inputTokens(), usage.outputTokens(), usage.totalTokens())).containsExactly(42, 18, 60);
            assertThat(usage.costUsd()).isEqualTo(0.0001);
            assertThat(usage.operations()).extracting(AgentUsage.OperationUsage::operation)
                    .containsExactly("summarize_sections", "summarize_release");
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.INFO);
                assertThat(event.getFormattedMessage()).isEqualTo("Task task-1 %s".formatted(usage.summaryLine()));
                assertThat(event.getMDCPropertyMap()).containsEntry("taskId", "task-1").doesNotContainKey("agentId");
            });
        }

        @Test
        void keepUsage_shouldStoreTheUsageFileOfAQuaiaAgent() {
            var usageFile = """
                    {"modelName": "m", "inputTokens": 1, "outputTokens": 2, "totalTokens": 3, "cacheReadTokens": 0, "requests": 1, \
                    "toolCalls": 0, "costUsd": null, "operations": []}""";
            var artifacts = List.of(usageArtifact(usageFile));

            taskArtifacts.keepUsage(task(new TaskStatus(TASK_STATE_COMPLETED), artifacts), "task-1");

            assertThat(storedUsage().totalTokens()).isEqualTo(3);
        }

        @Test
        void keepUsage_shouldStoreNothing_whenOnlyATokenUsageArtifactReportsUsage() {
            var records = """
                    [{"operationName": "summarize_sections", "responseModel": "m", "inputTokens": 3, "outputTokens": 2, \
                    "cachedTokens": 0}]""";

            taskArtifacts.keepUsage(task(new TaskStatus(TASK_STATE_COMPLETED), List.of(textArtifact("token_usage", records))), "task-1");

            verify(history, never()).updateUsage(anyString(), any());
            assertThat(logged.list).isEmpty();
        }

        @Test
        void keepUsage_shouldStoreNothingAndWarn_whenTheUsageArtifactIsInvalid() {
            taskArtifacts.keepUsage(task(new TaskStatus(TASK_STATE_COMPLETED), List.of(usageArtifact("not json"))), "task-1");

            verify(history, never()).updateUsage(anyString(), any());
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).startsWith("Failed to extract token usage for task task-1: ");
            });
        }

        @Test
        void keepUsage_shouldStoreNothing_whenTheAgentReportedNoUsage() {
            taskArtifacts.keepUsage(task(new TaskStatus(TASK_STATE_COMPLETED), List.of(textArtifact("result", "{}"))), "task-1");

            verify(history, never()).updateUsage(anyString(), any());
            assertThat(logged.list).isEmpty();
        }

        @Test
        void keepUsage_shouldThrowTheCancellation_whenTheThreadIsInterrupted() {
            var artifacts = List.of(usageArtifact("not json"));
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> taskArtifacts.keepUsage(task(new TaskStatus(TASK_STATE_COMPLETED), artifacts), "task-1"))
                        .isInstanceOf(CancellationException.class);
            } finally {
                assertThat(Thread.interrupted()).isTrue();
            }
        }

        private AgentUsage storedUsage() {
            var usage = ArgumentCaptor.forClass(AgentUsage.class);
            verify(history).updateUsage(eq("task-1"), usage.capture());
            return usage.getValue();
        }
    }

    private void assertFailure(Runnable call, String message) {
        assertFailure(call, message, false);
    }

    private void assertFailure(Runnable call, String message, boolean isMessageStart) {
        recordedErrors.clear();
        var thrown = assertThatThrownBy(call::run).isInstanceOfSatisfying(HttpFailure.class,
                failure -> assertThat(failure.status()).isEqualTo(INTERNAL_SERVER_ERROR));
        if (isMessageStart) {
            thrown.hasMessageStartingWith(message);
        } else {
            thrown.hasMessage(message);
        }
        assertThat(recordedErrors).singleElement().satisfies(error -> {
            assertThat(error.message()).startsWith(message);
            assertThat(error.taskId()).isNull();
            assertThat(error.agentId()).isNull();
        });
    }

    private static DispatchedTask task(TaskStatus status, List<Artifact> artifacts) {
        return new DispatchedTask("task-1", "agent-1", card("Executor", "http://agent-host:8001"), "remote-1", status, artifacts);
    }

    private static Message agentMessage(String text) {
        return Message.builder().role(ROLE_AGENT).messageId("message-1").parts(new TextPart(text)).build();
    }

    private static Artifact textArtifact(String name, String text) {
        return artifact(name, new TextPart(text));
    }

    private static Artifact artifact(String name, Part<?>... parts) {
        return Artifact.builder().artifactId("%s-id".formatted(name)).name(name).parts(List.of(parts)).build();
    }

    private static String operationUsage(String operation, int inputTokens, int outputTokens) {
        return """
                {"operation": "%s", "modelName": "gemini-3.5-flash", "requests": 1, "uncachedInputTokens": %d, \
                "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": %d, "toolCalls": 0, "costUsd": null}"""
                .formatted(operation, inputTokens, outputTokens);
    }

    private static Artifact usageArtifact(String usageFile) {
        return artifact("agentUsage", textFile("application/json", "usage.json", usageFile));
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(TaskArtifacts.class);
    }

    record SampleModel(String name, int value) {
        SampleModel {
            requireNonNull(name, "name is required");
        }
    }
}
