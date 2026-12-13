// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.a2a;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.AgentCardProducer.CardSpec;
import org.quaia.core.a2a.ConcurrentTaskExecutor;
import org.quaia.core.a2a.BoundedTaskExecutor.TaskRun;
import org.quaia.core.a2a.TaskEvents;
import org.quaia.core.clients.delegation.DelegationRequest;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;

import static java.util.UUID.randomUUID;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.quaia.core.a2a.TaskRequest.dataOf;
import static org.quaia.core.a2a.TaskRequest.singleData;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;

/**
 * The orchestrator's own A2A agent, through which the agents it supervises delegate a task to the registered agent whose capability fits
 * it: each request runs as a task of the agent the routing selects, several at the same time. Thread-safe.
 */
@Singleton
public final class DelegationExecutor extends ConcurrentTaskExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(DelegationExecutor.class);
    static final String CAPABILITY =
            "Delegates a task to the registered agent whose capability fits it and returns that agent's artifacts.";
    private static final Duration CANCEL_GRACE_PERIOD = Duration.ofSeconds(30);
    private static final List<String> JSON_MODES = List.of("application/json");
    private static final String CARD_NAME = "QuAIA Orchestrator";

    private final TaskDispatcher dispatcher;
    private final TaskArtifacts taskArtifacts;
    private final ErrorRecorder errors;

    @Inject
    DelegationExecutor(@NotNull TaskDispatcher dispatcher, @NotNull TaskArtifacts taskArtifacts, @NotNull ErrorRecorder errors) {
        super(CANCEL_GRACE_PERIOD);
        this.dispatcher = dispatcher;
        this.taskArtifacts = taskArtifacts;
        this.errors = errors;
    }

    /** The card of the delegation agent, served next to its endpoint. */
    public static @NotNull AgentCard cardOf(@NotNull AgentConfig config) {
        var skill = AgentSkill.builder()
                .id("task_delegation")
                .name("Task Delegation")
                .description(CAPABILITY)
                .tags(List.of("delegation", "routing"))
                .build();
        return new CardSpec(CARD_NAME, CAPABILITY, config.getAgentVersion(), JSON_MODES, JSON_MODES, List.of(skill), List.of(),
                "%s/".formatted(config.getOrchestratorDelegationUrl())).toAgentCard();
    }

    @Override
    protected void executeTask(@NotNull RequestContext context, @NotNull TaskEvents events, @NotNull TaskRun run) {
        events.startWork();
        DelegationRequest request;
        try {
            request = requestOf(context.getMessage());
        } catch (IllegalArgumentException e) {
            var reason = "Invalid delegation request: %s".formatted(e.getMessage());
            errors.record(reason, null, null, e);
            if (!run.endWork()) {
                events.fail(reason);
            }
            return;
        }
        try {
            var artifacts = delegate(request);
            if (!run.endWork()) {
                for (var artifact : artifacts) {
                    events.artifact(nameOf(artifact), artifact.parts());
                }
                events.complete();
            }
        } catch (CancellationException _) {
            // A cancel of the task sends the terminal event itself; any other cancellation of the delegation still ends the task.
            if (!run.endWork()) {
                events.cancel();
            }
        } catch (HttpFailure failure) {
            if (!run.endWork()) {
                events.fail(failure.getMessage());
            }
        } catch (RuntimeException | Error failure) {
            failAfter(failure, request, events, run);
        }
    }

    private List<Artifact> delegate(DelegationRequest request) {
        var message = Message.builder().role(ROLE_USER).messageId(randomUUID().toString()).parts(new DataPart(request.payload())).build();
        var task = dispatcher.delegate(message, request.capability(), request.displayName(),
                request.timeout(DelegationRequest.MAX_TIMEOUT));
        return taskArtifacts.artifactsOf(task, request.displayName());
    }

    private void failAfter(Throwable failure, DelegationRequest request, TaskEvents events, TaskRun run) {
        if (run.isCancelled()) {
            if (failure instanceof Error error) {
                LOG.error("Delegating the cancelled task '{}' ended with an error", request.displayName(), error);
                throw error;
            }
            return;
        }
        var reason = "Delegating the task '%s' failed: %s".formatted(request.displayName(), errorMessageOf(failure));
        errors.record(reason, null, null, failure);
        if (!run.endWork()) {
            events.fail(reason);
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private static @Nullable String nameOf(Artifact artifact) {
        var name = artifact.name();
        return name == null || name.isEmpty() ? null : name;
    }

    /**
     * Reads the delegation request of the message's single data part.
     *
     * @throws IllegalArgumentException with the reason when the message carries no single valid request
     */
    static @NotNull DelegationRequest requestOf(@Nullable Message message) {
        var data = message == null ? List.of() : dataOf(message);
        return singleData(data, DelegationRequest.class, "delegation request");
    }
}
