// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream.FollowedTask;
import org.quaia.core.logging.StructuredLogEncoder.StructuredLogLine;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRouter.Reservation;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.AgentLogParser;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.dashboard.StreamingHub;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentActivityEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.LogBatchEvent;
import org.quaia.orchestrator.dashboard.TaskHistory;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import static io.javalin.http.HttpStatus.GATEWAY_TIMEOUT;
import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.UUID.randomUUID;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.quaia.core.a2a.AgentCardProducer.SUPERVISED_SKILL_TAG;
import static org.quaia.core.a2a.BoundedTaskExecutor.LOGS_ARTIFACT;
import static org.quaia.core.a2a.TaskRequest.textOf;
import static org.quaia.core.a2a.client.A2aAgentClient.statusTextOf;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.OFFLINE;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;
import static org.quaia.orchestrator.agents.AgentRouter.TASK_EXECUTION_TIMEOUT;
import static org.quaia.orchestrator.agents.LogContext.logInContext;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.CANCELLED;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.COMPLETED;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.FAILED;
import static org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus.RUNNING;

/**
 * Sends a task to the agent that routing reserves for it, or to a pinned agent, and follows the agent's stream until the task ends,
 * keeping the task history, the dashboard and the registry right on every way it ends; thread-safe.
 */
@Singleton
public final class TaskDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(TaskDispatcher.class);
    private static final String NO_TIME_LEFT = "No time was left for task '%s' after waiting for an available agent.";
    private static final String STREAM_ENDED_EARLY = "Task '%s' iterator finished before completion.";
    private static final String STREAM_ENDED_EARLY_REASON = "Iterator finished before completion";
    private static final String TIMED_OUT = "Task '%s' timed out while waiting for completion on agent host '%s'.";
    private static final String TIMED_OUT_REASON = "Task timed out";
    private static final String DEADLINE_PASSED = "Task for %s wasn't complete within timeout on agent host '%s'.";
    private static final String DEADLINE_PASSED_REASON = "Timeout waiting for completion";
    private static final String CANCELLED_MESSAGE = "Task '%s' was cancelled.";
    private static final String CANCELLED_REASON = "Task was cancelled";

    private final AgentRouter router;
    private final AgentRegistry registry;
    private final A2aAgentClient a2aClient;
    private final OrchestratorConfig config;
    private final TaskHistory history;
    private final StreamingHub hub;
    private final ErrorRecorder errors;
    private final TaskEnd taskEnd;
    private final TaskArtifacts taskArtifacts;
    private final InstantSource clock;

    /**
     * A task an agent ended with a terminal status, with the agent that ran it, which routing may have chosen instead of the proposed one.
     *
     * @param taskId       the orchestrator's id of the task, under which the dashboard shows it
     * @param remoteTaskId the agent's own id of the task, from its last status update
     * @param artifacts    the artifacts the agent sent, its streamed log lines collected into one {@code logs} file artifact
     */
    public record DispatchedTask(@NotNull String taskId, @NotNull String agentId, @NotNull AgentCard card, @Nullable String remoteTaskId,
                                 @NotNull TaskStatus status, @NotNull List<Artifact> artifacts) {
        public DispatchedTask {
            artifacts = List.copyOf(artifacts);
        }
    }

    /** How long a task may run once an agent took it, which also bounds the wait for an agent, and the message of its timeout. */
    public record TaskTimeout(@NotNull Duration limit, @NotNull String message) {
    }

    @Inject
    TaskDispatcher(@NotNull AgentRouter router, @NotNull AgentRegistry registry, @NotNull A2aAgentClient a2aClient,
                   @NotNull OrchestratorConfig config, @NotNull TaskHistory history, @NotNull StreamingHub hub,
                   @NotNull ErrorRecorder errors, @NotNull TaskEnd taskEnd, @NotNull TaskArtifacts taskArtifacts) {
        this(router, registry, a2aClient, config, history, hub, errors, taskEnd, taskArtifacts, InstantSource.system());
    }

    TaskDispatcher(AgentRouter router, AgentRegistry registry, A2aAgentClient a2aClient, OrchestratorConfig config, TaskHistory history,
                   StreamingHub hub, ErrorRecorder errors, TaskEnd taskEnd, TaskArtifacts taskArtifacts, InstantSource clock) {
        this.router = router;
        this.registry = registry;
        this.a2aClient = a2aClient;
        this.config = config;
        this.history = history;
        this.hub = hub;
        this.errors = errors;
        this.taskEnd = taskEnd;
        this.taskArtifacts = taskArtifacts;
        this.clock = clock;
    }

    /** Sends the input as one text part of a user message, as {@link #send} does without a timeout of its own. */
    public @NotNull DispatchedTask sendText(@NotNull String input, @NotNull String taskDescription, @Nullable String pinnedAgentId) {
        var message = Message.builder().role(ROLE_USER).messageId(randomUUID().toString()).parts(new TextPart(input)).build();
        return send(message, taskDescription, pinnedAgentId, null);
    }

    /**
     * Sends the message to the pinned agent, or to the one routing reserves, and returns the task once the agent ended it with a terminal
     * status; a given timeout bounds the wait for an agent and, from the moment an agent took it, the task, without one the wait gets
     * the task execution timeout and the task the configured one of a supervised or an unattended agent.
     *
     * @throws HttpFailure   with the status of the reservation's refusal, 500 when the stream ends before a terminal status and 504,
     *                               with the timeout's message when one is given, when the task runs out of time
     * @throws CancellationException when the calling thread is interrupted
     */
    public @NotNull DispatchedTask send(@NotNull Message message, @NotNull String taskDescription, @Nullable String pinnedAgentId,
                                        @Nullable TaskTimeout timeout) {
        return dispatch(message, taskDescription, new Dispatch(randomUUID().toString(), taskDescription, timeout), pinnedAgentId, null);
    }

    /**
     * Sends the message like {@link #send} to the agent routing reserves for the capability, naming the task by the task name; the
     * timeout covers the wait for an agent and the task together.
     *
     * @throws HttpFailure as {@link #send} does, and with 503 when no time is left after the wait
     */
    public @NotNull DispatchedTask delegate(@NotNull Message message, @NotNull String capability, @NotNull String taskName,
                                            @NotNull Duration timeout) {
        return dispatch(message, capability, new Dispatch(randomUUID().toString(), taskName, null), null, timeout);
    }

    private DispatchedTask dispatch(Message message, String routedTask, Dispatch dispatch, @Nullable String pinnedAgentId,
                                    @Nullable Duration sharedTimeout) {
        var deadline = sharedTimeout == null ? null : clock.instant().plus(sharedTimeout);
        try {
            dispatch.reservation = pinnedAgentId == null
                    ? router.reserveWaiting(routedTask, dispatch.taskId, waitLimitOf(dispatch, sharedTimeout))
                    : router.reservePinned(pinnedAgentId, dispatch.taskId);
            var taskTimeout = taskTimeoutUntil(deadline, dispatch);
            var agentId = dispatch.agentId();
            history.add(TaskRecord.started(dispatch.taskId, agentId, registry.nameOf(agentId), dispatch.description, RUNNING,
                    clock.instant()));
            try (var stream = a2aClient.send(dispatch.card(), message, config.getAgentAuthHeaders())) {
                return follow(stream, dispatch, taskTimeout);
            }
        } catch (HttpFailure failure) {
            throw failure;
        } catch (CancellationException cancellation) {
            endCancelled(dispatch, cancellation);
            throw cancellation;
        } catch (RuntimeException | Error failure) {
            endAfterFailure(dispatch, failure);
            throw failure;
        }
    }

    private static Duration waitLimitOf(Dispatch dispatch, @Nullable Duration sharedTimeout) {
        return dispatch.ownTimeout == null ? requireNonNullElse(sharedTimeout, TASK_EXECUTION_TIMEOUT) : dispatch.ownTimeout.limit();
    }

    private Duration taskTimeoutUntil(@Nullable Instant deadline, Dispatch dispatch) {
        if (dispatch.ownTimeout != null) {
            return dispatch.ownTimeout.limit();
        }
        if (deadline == null) {
            return isSupervised(dispatch.card()) ? config.getSupervisedTestExecutionTaskTimeout() : config.getTestExecutionTaskTimeout();
        }
        var taskTimeout = Duration.between(clock.instant(), deadline);
        if (!taskTimeout.isPositive()) {
            taskEnd.freeSlot(dispatch.agentId(), dispatch.taskId);
            throw errors.fail(SERVICE_UNAVAILABLE, NO_TIME_LEFT.formatted(dispatch.description), dispatch.taskId, dispatch.agentId(), null);
        }
        return taskTimeout;
    }

    // A supervised agent's task waits for its operator, who may take much longer than an unattended run is allowed to
    private static boolean isSupervised(AgentCard card) {
        return card.skills().stream().anyMatch(skill -> skill.tags() != null && skill.tags().contains(SUPERVISED_SKILL_TAG));
    }

    private DispatchedTask follow(AgentStream stream, Dispatch dispatch, Duration taskTimeout) {
        var collected = new ArrayList<Artifact>();
        var logs = new StreamedLogs(history, hub, dispatch.taskId, dispatch.agentId());
        FollowedTask task;
        try {
            task = stream.follow(taskTimeout, clock, event -> react(event, dispatch, logs, collected));
        } catch (TimeoutException e) {
            throw timedOut(dispatch, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf(CANCELLED_MESSAGE.formatted(dispatch.description), e);
        }
        return switch (task.end()) {
            case TERMINAL_STATUS -> completed(dispatch, requireNonNull(task.status()), collected);
            case STREAM_CLOSED -> throw endedEarly(dispatch);
            case DEADLINE_PASSED -> throw deadlinePassed(dispatch);
        };
    }

    private void react(ClientEvent event, Dispatch dispatch, StreamedLogs logs, List<Artifact> collected) {
        switch (event) {
            case TaskUpdateEvent update -> {
                switch (update.getUpdateEvent()) {
                    case TaskStatusUpdateEvent statusUpdate -> {
                        dispatch.remoteTaskId = statusUpdate.taskId();
                        if (!AgentStream.isTerminal(statusUpdate.status().state())) {
                            showProgress(dispatch, statusUpdate);
                        }
                    }
                    case TaskArtifactUpdateEvent artifactUpdate -> logs.accept(artifactUpdate).ifPresent(collected::add);
                }
            }
            case MessageEvent messageEvent -> logInContext(dispatch.taskId, dispatch.agentId(), () -> LOG.info(
                    "Received a message from agent in the scope of the task '{}': {}", dispatch.description,
                    textOf(messageEvent.getMessage()).orElse("")));
            case TaskEvent _ -> {
                // The task object an agent may answer with first carries nothing the status and artifact updates do not.
            }
        }
    }

    private DispatchedTask completed(Dispatch dispatch, TaskStatus status, List<Artifact> collected) {
        var agentId = dispatch.agentId();
        logInContext(dispatch.taskId, agentId, () -> LOG.info("Task '{}' was completed with status '{}'.", dispatch.description,
                status.state().name()));
        var isCompleted = status.state() == TASK_STATE_COMPLETED;
        var task = new DispatchedTask(dispatch.taskId, agentId, dispatch.card(), dispatch.remoteTaskId, status, collected);
        // Before the task's end is published, on which the dashboard reloads the task's logs and usage.
        taskArtifacts.keepExecutionLogs(task, dispatch.taskId);
        taskArtifacts.keepUsage(task, dispatch.taskId);
        taskEnd.finish(dispatch.taskId, agentId, isCompleted ? COMPLETED : FAILED, isCompleted ? null : statusTextOf(status));
        taskEnd.freeSlot(agentId, dispatch.taskId);
        return task;
    }

    private void showProgress(Dispatch dispatch, TaskStatusUpdateEvent statusUpdate) {
        var state = statusUpdate.status().state();
        if (state != TASK_STATE_WORKING) {
            LOG.debug("Task for {} is in '{}' state.", dispatch.description, state.name());
            return;
        }
        var activity = statusTextOf(statusUpdate.status());
        if (!activity.isEmpty()) {
            history.setCurrentActivity(dispatch.taskId, activity);
            hub.publishGlobal(new AgentActivityEvent(dispatch.taskId, dispatch.agentId(), activity));
        }
    }

    // The stream ending without a terminal status is a protocol failure, not the agent's, so the agent keeps its status.
    private HttpFailure endedEarly(Dispatch dispatch) {
        taskEnd.finish(dispatch.taskId, dispatch.agentId(), FAILED, STREAM_ENDED_EARLY_REASON);
        taskEnd.freeSlot(dispatch.agentId(), dispatch.taskId);
        return errors.fail(INTERNAL_SERVER_ERROR, STREAM_ENDED_EARLY.formatted(dispatch.description), dispatch.taskId, dispatch.agentId(),
                null);
    }

    private HttpFailure timedOut(Dispatch dispatch, TimeoutException timeout) {
        var message = timeoutMessageOf(dispatch, TIMED_OUT);
        logInContext(dispatch.taskId, dispatch.agentId(), () -> LOG.error(message));
        taskEnd.finish(dispatch.taskId, dispatch.agentId(), FAILED, TIMED_OUT_REASON);
        taskEnd.breakAgent(dispatch.agentId(), dispatch.taskId, TASK_STUCK, dispatch.remoteTaskId);
        return errors.fail(GATEWAY_TIMEOUT, message, dispatch.taskId, dispatch.agentId(), timeout);
    }

    // Unlike a timeout while waiting for an event, a deadline passing between two events names no stuck task.
    private HttpFailure deadlinePassed(Dispatch dispatch) {
        taskEnd.finish(dispatch.taskId, dispatch.agentId(), FAILED, DEADLINE_PASSED_REASON);
        taskEnd.breakAgent(dispatch.agentId(), dispatch.taskId, TASK_STUCK, null);
        return errors.fail(GATEWAY_TIMEOUT, timeoutMessageOf(dispatch, DEADLINE_PASSED), dispatch.taskId, dispatch.agentId(), null);
    }

    private static String timeoutMessageOf(Dispatch dispatch, String genericMessage) {
        return dispatch.ownTimeout == null
                ? genericMessage.formatted(dispatch.description, AgentRegistry.hostOf(dispatch.card()))
                : dispatch.ownTimeout.message();
    }

    // The agent may still run the task, so it stays broken until the recovery has cancelled the task.
    private void endCancelled(Dispatch dispatch, CancellationException cancellation) {
        if (dispatch.reservation == null) {
            return;
        }
        var agentId = dispatch.agentId();
        errors.record(CANCELLED_MESSAGE.formatted(dispatch.description), dispatch.taskId, agentId, cancellation);
        finishAfter(cancellation, dispatch, CANCELLED, CANCELLED_REASON);
        taskEnd.breakAgent(agentId, dispatch.taskId, TASK_STUCK, dispatch.remoteTaskId);
    }

    // A failure to reach the agent most likely means it is offline.
    private void endAfterFailure(Dispatch dispatch, Throwable failure) {
        var agentId = dispatch.reservation == null ? null : dispatch.agentId();
        var host = agentId == null ? AgentRegistry.hostOf(null) : AgentRegistry.hostOf(registry.cardOf(agentId).orElse(null));
        if (agentId == null) {
            logInContext(dispatch.taskId, null, () -> LOG.error("Error communicating with an agent on host '{}'.", host, failure));
            return;
        }
        logInContext(dispatch.taskId, agentId, () -> LOG.error("Error communicating with agent {} on host '{}'.", agentId, host, failure));
        finishAfter(failure, dispatch, FAILED, requireNonNullElse(failure.getMessage(), ""));
        taskEnd.breakAgent(agentId, dispatch.taskId, OFFLINE, null);
    }

    private void finishAfter(Throwable failure, Dispatch dispatch, TaskHistory.TaskStatus status, String reason) {
        try {
            taskEnd.finish(dispatch.taskId, dispatch.agentId(), status, reason);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /** The state of one dispatch that its endings read: the task's own timeout, the reserved agent and the agent's id of the task. */
    private static final class Dispatch {
        private final String taskId;
        private final String description;
        private final @Nullable TaskTimeout ownTimeout;
        private @Nullable Reservation reservation;
        private @Nullable String remoteTaskId;

        private Dispatch(String taskId, String description, @Nullable TaskTimeout ownTimeout) {
            this.taskId = taskId;
            this.description = description;
            this.ownTimeout = ownTimeout;
        }

        private String agentId() {
            return requireNonNull(reservation).agentId();
        }

        private AgentCard card() {
            return requireNonNull(reservation).card();
        }
    }

    /**
     * Follows the log artifact an agent streams for one task and forwards every chunk's lines to the task's logs and to the agent's
     * dashboard subscribers. Not thread-safe; one instance per task.
     */
    static final class StreamedLogs {
        private static final String TEXT_MEDIA_TYPE = "text/plain";

        private final TaskHistory history;
        private final StreamingHub hub;
        private final String taskId;
        private final String agentId;
        private @Nullable String logArtifactId;
        private int entryCount;

        StreamedLogs(@NotNull TaskHistory history, @NotNull StreamingHub hub, @NotNull String taskId, @NotNull String agentId) {
            this.history = history;
            this.hub = hub;
            this.taskId = taskId;
            this.agentId = agentId;
        }

        /**
         * Handles one artifact update and returns the artifact the task's result keeps for it: any other artifact as it is, nothing for a
         * log chunk, so that the task keeps only the log files the agent returns with its result.
         */
        @NotNull Optional<Artifact> accept(@NotNull TaskArtifactUpdateEvent update) {
            var artifact = update.artifact();
            if (!isLogChunk(artifact)) {
                return Optional.of(artifact);
            }
            if (logArtifactId == null) {
                logArtifactId = artifact.artifactId();
            }
            var newLines = linesOf(artifact);
            if (!newLines.isEmpty()) {
                forward(newLines);
            }
            return Optional.empty();
        }

        private boolean isLogChunk(Artifact artifact) {
            return LOGS_ARTIFACT.equals(artifact.name()) || (logArtifactId != null && logArtifactId.equals(artifact.artifactId()));
        }

        private void forward(List<String> newLines) {
            history.appendLogBatch(taskId, newLines);
            var entries = AgentLogParser.parse(newLines, taskId, agentId, entryCount);
            entryCount += entries.size();
            if (!entries.isEmpty()) {
                hub.publishAgent(agentId, new LogBatchEvent(taskId, entries));
            }
        }

        private static List<String> linesOf(Artifact artifact) {
            return artifact.parts().stream()
                    .flatMap(part -> textFileOf(part).stream())
                    .flatMap(file -> StructuredLogLine.lines(new String(Base64.getDecoder().decode(file.bytes()), UTF_8)).stream())
                    .toList();
        }

        private static Optional<FileWithBytes> textFileOf(Part<?> part) {
            return part instanceof FilePart(FileWithBytes file, _) && TEXT_MEDIA_TYPE.equals(file.mimeType())
                    ? Optional.of(file)
                    : Optional.empty();
        }
    }
}
