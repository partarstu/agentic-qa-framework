// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.TaskTokenUsage;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;
import org.quaia.core.dto.TestCaseRun.ExecutionLogFiles;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.dashboard.TaskHistory;

import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static java.util.Objects.requireNonNullElse;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.quaia.core.a2a.client.A2aAgentClient.statusTextOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;
import static org.quaia.orchestrator.agents.LogContext.logInContext;

/** Reads the results, files, logs and usage that an agent returned with a dispatched task; thread-safe. */
@Singleton
public final class TaskArtifacts {
    private static final Logger LOG = LoggerFactory.getLogger(TaskArtifacts.class);
    private static final String UNEXPECTED_STATUS = "Task for %s has an unexpected status '%s'. Root cause: %s";
    private static final String NO_RESULTS = "Received no execution results from the agent after it executed %s.";
    private static final String NO_TEXT_RESULTS = "Received no text results from the agent after it executed %s.";
    private static final String NOT_ONE_TEXT = "Expected exactly one text artifact for model parsing in task '%s', but received %d.";
    private static final String UNPARSABLE_REPLY = "Failed to parse agent response for task '%s' as %s. Content was: %s. Error: %s";
    private static final String ERROR_MESSAGE_FIELD = "errorMessage";
    private static final int CONTENT_PREVIEW_LENGTH = 500;
    private static final String CONTENT_CUT_MARK = "...";

    private final TaskHistory history;
    private final ErrorRecorder errors;

    /** What an agent's text result held: the expected result, or the error of a task the agent could not complete. */
    public sealed interface AgentReply<T> {

        record Result<T>(@NotNull T value) implements AgentReply<T> {
        }

        record Failure<T>(@NotNull AgentExecutionError error) implements AgentReply<T> {
        }
    }

    @Inject
    TaskArtifacts(@NotNull TaskHistory history, @NotNull ErrorRecorder errors) {
        this.history = history;
        this.errors = errors;
    }

    /**
     * The artifacts of a task the agent completed.
     *
     * @throws HttpFailure with 500 when the task did not complete or the agent returned no artifact
     */
    public @NotNull List<Artifact> artifactsOf(@NotNull DispatchedTask task, @NotNull String taskDescription) {
        requireCompleted(task, taskDescription);
        if (task.artifacts().isEmpty()) {
            throw failure(NO_RESULTS.formatted(taskDescription), null);
        }
        return task.artifacts();
    }

    /**
     * Checks that the agent completed the task.
     *
     * @throws HttpFailure with 500, naming the task's status and its message, when the agent ended the task otherwise
     */
    public void requireCompleted(@NotNull DispatchedTask task, @NotNull String taskDescription) {
        var status = task.status();
        if (status.state() != TASK_STATE_COMPLETED) {
            throw failure(UNEXPECTED_STATUS.formatted(taskDescription, status.state().name(), statusTextOf(status)), null);
        }
    }

    /**
     * The non-empty text parts of every artifact except the usage report, in their order.
     *
     * @throws HttpFailure with 500 when a text is required and there is none
     */
    public @NotNull List<String> textsOf(@NotNull List<Artifact> artifacts, @NotNull String taskDescription, boolean isTextRequired) {
        var texts = artifacts.stream()
                .filter(artifact -> !isUsageReport(artifact))
                .flatMap(artifact -> artifact.parts().stream())
                .<String>mapMulti((part, textsOut) -> {
                    if (part instanceof TextPart(var text, _, _) && text != null && !text.isEmpty()) {
                        textsOut.accept(text);
                    }
                })
                .toList();
        if (isTextRequired && texts.isEmpty()) {
            throw failure(NO_TEXT_RESULTS.formatted(taskDescription), null);
        }
        return texts;
    }

    /**
     * Reads the one text result of the artifacts as the agent's execution error when it is one, otherwise as the given type, ignoring
     * fields the type lacks.
     *
     * @throws HttpFailure with 500 when there is not exactly one text or it is neither an execution error nor of the type
     */
    public <T> @NotNull AgentReply<T> replyOf(@NotNull List<Artifact> artifacts, @NotNull String taskDescription, @NotNull Class<T> type) {
        var texts = textsOf(artifacts, taskDescription, true);
        if (texts.size() != 1) {
            throw failure(NOT_ONE_TEXT.formatted(taskDescription, texts.size()), null);
        }
        var text = texts.getFirst();
        var executionError = executionErrorOf(text);
        if (executionError.isPresent()) {
            LOG.warn("Agent returned an execution error for task '{}': {}", taskDescription, executionError.get().errorMessage());
            return new AgentReply.Failure<>(executionError.get());
        }
        try {
            return new AgentReply.Result<>(JsonMappers.fromJson(text, type));
        } catch (IllegalArgumentException e) {
            throw failure(UNPARSABLE_REPLY.formatted(taskDescription, type.getSimpleName(), previewOf(text), e.getMessage()), e);
        }
    }

    /** The inline files of every artifact except the {@code agentUsage} report, in their order. */
    public static @NotNull List<FileArtifact> filesOf(@NotNull List<Artifact> artifacts) {
        return artifacts.stream()
                .filter(artifact -> !isUsageReport(artifact))
                .flatMap(artifact -> artifact.parts().stream())
                .<FileArtifact>mapMulti((part, filesOut) -> {
                    if (part instanceof FilePart(FileWithBytes file, _)) {
                        filesOut.accept(new FileArtifact(requireNonNullElse(file.name(), ""), Base64.getDecoder().decode(file.bytes()),
                                requireNonNullElse(file.mimeType(), "")));
                    }
                })
                .toList();
    }

    /** Replaces the task's streamed log lines by the execution log files the agent returned, if it returned any; a failure is a warning. */
    void keepExecutionLogs(@NotNull DispatchedTask task, @NotNull String taskId) {
        try {
            var executionLogs = ExecutionLogFiles.of(filesOf(task.artifacts()));
            if (!executionLogs.isEmpty()) {
                history.updateLogs(taskId, executionLogs);
            }
        } catch (RuntimeException e) {
            rethrowIfCancelled("Keeping the logs of task %s".formatted(taskId), e);
            LOG.warn("Failed to extract logs for task {}: {}", taskId, errorMessageOf(e));
        }
    }

    /** Stores and logs the usage the agent reported with the task, if it reported any; an invalid report is a warning. */
    void keepUsage(@NotNull DispatchedTask task, @NotNull String taskId) {
        try {
            var usage = AgentUsage.reportedIn(task.artifacts());
            if (usage.isPresent()) {
                history.updateUsage(taskId, usage.get());
                logInContext(taskId, null, () -> LOG.info("Task {} {}", taskId, usage.get().summaryLine()));
            }
        } catch (RuntimeException e) {
            rethrowIfCancelled("Keeping the token usage of task %s".formatted(taskId), e);
            LOG.warn("Failed to extract token usage for task {}: {}", taskId, errorMessageOf(e));
        }
    }

    private HttpFailure failure(String message, @Nullable Throwable cause) {
        return errors.fail(INTERNAL_SERVER_ERROR, message, null, null, cause);
    }

    private static boolean isUsageReport(Artifact artifact) {
        return TaskTokenUsage.ARTIFACT_NAME.equals(artifact.name());
    }

    // Text that is no JSON object with a text error message is no execution error, and is read as the expected type instead.
    private static Optional<AgentExecutionError> executionErrorOf(String text) {
        try {
            var errorMessage = JsonMappers.fromJson(text, JsonNode.class).path(ERROR_MESSAGE_FIELD);
            return errorMessage.isTextual() ? Optional.of(new AgentExecutionError(errorMessage.textValue())) : Optional.empty();
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
    }

    private static String previewOf(String text) {
        if (text.codePointCount(0, text.length()) <= CONTENT_PREVIEW_LENGTH) {
            return text;
        }
        return "%s%s".formatted(text.substring(0, text.offsetByCodePoints(0, CONTENT_PREVIEW_LENGTH)), CONTENT_CUT_MARK);
    }
}
