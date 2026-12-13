// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.delegation;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.A2aAgentClient.A2aCallException;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream.FollowedTask;

import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import static java.util.UUID.randomUUID;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.quaia.core.InboundCredentialCheck.API_KEY_HEADER;
import static org.quaia.core.a2a.TaskRequest.textOf;
import static org.quaia.core.a2a.client.A2aAgentClient.AgentStream.FollowedTask.End.DEADLINE_PASSED;
import static org.quaia.core.clients.delegation.DelegationRequest.MAX_TASK_NAME_LENGTH;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.JsonMappers.toData;

/**
 * Delegates a task to the agent that offers a capability through the orchestrator's A2A delegation endpoint, which routes it by the
 * capability, and returns the artifacts of the delegated task without interpreting them. Thread-safe: every delegation runs on its own
 * HTTP client.
 */
public final class DelegationClient {
    private static final double NANOS_PER_SECOND = 1e9;

    private final String delegationUrl;
    private final @Nullable String apiKey;
    private final Duration timeout;
    private final A2aAgentClient a2aClient;

    public DelegationClient(@NotNull AgentConfig config, @NotNull Duration timeout) {
        this(config, timeout, new A2aAgentClient());
    }

    DelegationClient(AgentConfig config, Duration timeout, A2aAgentClient a2aClient) {
        this.delegationUrl = config.getOrchestratorDelegationUrl();
        this.apiKey = config.getInternalServiceApiKey().orElse(null);
        this.timeout = timeout;
        this.a2aClient = a2aClient;
    }

    /**
     * Sends the input to the agent that offers the capability and returns the artifacts of the task it completed.
     *
     * @param taskName the name the dashboard shows for the delegated task, put on one line and shortened to its longest allowed length
     * @throws DelegationException when the task cannot be sent, fails or runs out of time
     * @throws CancellationException when the calling thread is interrupted
     */
    public @NotNull List<Artifact> delegate(@NotNull String capability, @NotNull Object input, @NotNull String taskName) {
        if (apiKey == null) {
            throw new DelegationException("INTERNAL_SERVICE_API_KEY is not configured.");
        }
        var message = messageFor(capability, input, taskNameOf(taskName));
        var headers = Map.of(API_KEY_HEADER, apiKey);
        var deadline = System.nanoTime() + timeout.toNanos();
        try {
            var card = a2aClient.fetchCard(delegationUrl, headers, timeout);
            FollowedTask task;
            try (var stream = a2aClient.send(card, message, headers)) {
                task = stream.follow(timeLeftUntil(deadline), InstantSource.system(), _ -> {
                });
            }
            if (task.end() == DEADLINE_PASSED) {
                throw new DelegationException(noAnswerInTime());
            }
            return artifactsOfCompletedTask(task);
        } catch (TimeoutException e) {
            throw new DelegationException(noAnswerInTime(), e);
        } catch (A2aCallException e) {
            throw new DelegationException("The delegation request failed: %s".formatted(e.getCause()), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("The delegated task '%s' was interrupted".formatted(taskName), e);
        }
    }

    static String taskNameOf(String taskName) {
        var name = taskName.replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
        if (name.codePointCount(0, name.length()) <= MAX_TASK_NAME_LENGTH) {
            return name;
        }
        return "%s…".formatted(name.substring(0, name.offsetByCodePoints(0, MAX_TASK_NAME_LENGTH - 1)));
    }

    private Message messageFor(String capability, Object input, String taskName) {
        var delegation = new DelegationRequest(capability, toData(input), timeout.toNanos() / NANOS_PER_SECOND, taskName);
        return Message.builder().role(Message.Role.ROLE_USER).messageId(randomUUID().toString()).parts(new DataPart(toData(delegation)))
                .build();
    }

    private String noAnswerInTime() {
        return "No answer arrived within %d s.".formatted((long) Math.rint(timeout.toNanos() / NANOS_PER_SECOND));
    }

    private static List<Artifact> artifactsOfCompletedTask(FollowedTask task) {
        var status = task.status();
        if (status == null || status.state() != TASK_STATE_COMPLETED) {
            var state = status == null ? "no status" : status.state().name();
            var reason = status == null || status.message() == null ? "no reason given" : textOf(status.message()).orElse("");
            throw new DelegationException("The delegated task ended with %s: %s".formatted(state, reason));
        }
        return task.artifacts();
    }

    private static Duration timeLeftUntil(long deadline) {
        return Duration.ofNanos(deadline - System.nanoTime());
    }

    /** A delegated task could not be sent, failed or ran out of time. */
    public static final class DelegationException extends RuntimeException {
        DelegationException(String message) {
            super(message);
        }

        DelegationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
