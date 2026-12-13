// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import dev.langchain4j.data.message.Content;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentSkill;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.utils.CommonUtils;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.AgentSelected;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.NoSuitableAgent;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.SuitableAgentBusy;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.NOT_FOUND;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.utils.CommonUtils.shortestDecimalText;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;
import static org.quaia.orchestrator.agents.LogContext.logInContext;

/**
 * Chooses the registered agents for a task with the routing models and reserves the chosen one, waiting while every suitable agent is
 * busy; thread-safe.
 */
@Singleton
public final class AgentRouter {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRouter.class);
    /** How long a task without a limit of its own waits for a suitable agent, and how long a cancel may take. */
    public static final Duration TASK_EXECUTION_TIMEOUT = Duration.ofSeconds(500);
    static final Duration RESERVATION_RETRY_INTERVAL = Duration.ofSeconds(10);
    private static final double NANOS_PER_SECOND = SECONDS.toNanos(1);
    static final String NO_AGENTS_REGISTERED = "No agents are registered with the orchestrator.";
    private static final String EMPTY_REGISTRY_MESSAGE = "Orchestrator has currently no registered agents.";
    private static final String NO_DECISION_YET = "no routing decision was made";
    private static final String WAIT_TIMEOUT_MESSAGE = """
            Timeout waiting for an available agent to handle task '%s'. A suitable agent exists but none of the suitable agents became \
            available within %s seconds. Last routing justification: %s""";
    private static final String EARLIER_SELECTION_KEPT = """
            Routing found no suitable agent for task '{}' after selecting agent ID '{}', which is still registered, so the task keeps \
            waiting for it: {}""";
    private static final String UNKNOWN_AGENT_NAME = "Unknown";
    private static final String PINNED_AGENT_UNKNOWN = "Execution agent was not found.";
    private static final String PINNED_AGENT_BROKEN = "Execution agent is unavailable.";
    private static final String PINNED_AGENT_BUSY = "Execution agent is busy.";
    private static final String ROUTING_REQUEST = """
            Target task description: "%s".

            The list of all registered with you agents:
            %s""";

    private final AgentRegistry registry;
    private final OrchestratorModels models;
    private final ErrorRecorder errors;
    private final InstantSource clock;
    private final Sleeper sleeper;
    private final Object selectionLock = new Object();

    /** The agent reserved for a task, with its card. */
    public record Reservation(@NotNull String agentId, @NotNull AgentCard card) {
    }

    /** Waits between two attempts, ending the wait with a cancellation of the given message when interrupted. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(@NotNull Duration duration, @NotNull String cancelledMessage);
    }

    @Inject
    AgentRouter(@NotNull AgentRegistry registry, @NotNull OrchestratorModels models, @NotNull ErrorRecorder errors) {
        this(registry, models, errors, InstantSource.system(), CommonUtils::sleepOrCancel);
    }

    AgentRouter(AgentRegistry registry, OrchestratorModels models, ErrorRecorder errors, InstantSource clock, Sleeper sleeper) {
        this.registry = registry;
        this.models = models;
        this.errors = errors;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /** Reserves a suitable agent for the task as {@link #reserveWaiting(String, String, Duration)} does, waiting the default time. */
    public @NotNull Reservation reserveWaiting(@NotNull String taskDescription, @NotNull String taskId) {
        return reserveWaiting(taskDescription, taskId, TASK_EXECUTION_TIMEOUT);
    }

    /**
     * Reserves the agent the routing model selects for the task, waiting at most the given time for a suitable agent to become free;
     * the model is asked again whenever the registry it saw changed.
     *
     * @throws org.quaia.core.JavalinAppFactory.HttpFailure with 404 when no agent is registered or none can execute
     *                                                                         the task, and with 503 when no suitable agent became free
     *                                                                         in time
     * @throws java.util.concurrent.CancellationException        when the calling thread is interrupted
     */
    public @NotNull Reservation reserveWaiting(@NotNull String taskDescription, @NotNull String taskId, @NotNull Duration maxWait) {
        if (registry.isEmpty()) {
            throw errors.fail(NOT_FOUND, EMPTY_REGISTRY_MESSAGE, taskId, null, null);
        }
        var start = clock.instant();
        var routing = new Routing(taskDescription, taskId);
        while (Duration.between(start, clock.instant()).compareTo(maxWait) < 0) {
            var decision = routing.decisionFor(describeAgents());
            var reservation = reserveSelected(decision, taskDescription, taskId);
            if (reservation.isPresent()) {
                return reservation.get();
            }
            waitBeforeRetry(taskDescription);
        }
        var message = WAIT_TIMEOUT_MESSAGE.formatted(taskDescription, shortestDecimalText(maxWait.toNanos() / NANOS_PER_SECOND),
                routing.lastJustification);
        throw errors.fail(SERVICE_UNAVAILABLE, message, taskId, null, null);
    }

    /**
     * Reserves a slot of the given agent for the task, as a run pinned to that agent needs.
     *
     * @throws HttpFailure with 404 for an unknown agent, with 503 for a broken one and with 409 for one without a free slot
     */
    @NotNull Reservation reservePinned(@NotNull String agentId, @NotNull String taskId) {
        synchronized (selectionLock) {
            var card = registry.cardOf(agentId).orElseThrow(() -> new HttpFailure(NOT_FOUND, PINNED_AGENT_UNKNOWN));
            if (registry.statusOf(agentId) == BROKEN) {
                throw new HttpFailure(SERVICE_UNAVAILABLE, PINNED_AGENT_BROKEN);
            }
            if (registry.reserveTask(agentId, taskId).isEmpty()) {
                throw new HttpFailure(CONFLICT, PINNED_AGENT_BUSY);
            }
            return new Reservation(agentId, card);
        }
    }

    /**
     * Every registered agent the routing model selects for the task among the ones that are available now, in the model's order; none
     * without a model call when no agent is registered.
     */
    public @NotNull List<String> selectAll(@NotNull String taskDescription) {
        var agentsInfo = describeAgents();
        if (agentsInfo.isEmpty()) {
            return List.of();
        }
        var agent = models.multiRoutingAgent();
        var selection = models.run(agent, () -> agent.selectAgents(routingRequest(taskDescription, agentsInfo)))
                .resultOrThrow("The routing model ended without a selection for task '%s'.".formatted(taskDescription));
        var availableAgentIds = Set.copyOf(registry.availableAgents());
        var selectedAgentIds = selection.ids().stream().filter(availableAgentIds::contains).toList();
        if (selectedAgentIds.size() < selection.ids().size() || selectedAgentIds.isEmpty()) {
            LOG.warn("Routing decision for task '{}': selected {} of {} agent(s); justification: {}", taskDescription,
                    selectedAgentIds.size(), selection.ids().size(), selection.justification());
        }
        for (var agentId : selectedAgentIds) {
            LOG.info("Selected agent '{}' with ID '{}' for task '{}'.", registry.nameOf(agentId), agentId, taskDescription);
        }
        return selectedAgentIds;
    }

    /** Every registered agent with its identity, capabilities and current availability, one line each, as the routing models read them. */
    @NotNull String describeAgents() {
        return registry.allCards().entrySet().stream()
                .map(entry -> "- ID: %s, %s, Availability: %s\n".formatted(entry.getKey(), describeCard(entry.getValue()),
                        availabilityOf(entry.getKey())))
                .collect(joining());
    }

    /** The routing model's decision for the task over the described registry; no model call when no agent is registered. */
    @NotNull RoutingDecision route(@NotNull String taskDescription, @NotNull String agentsInfo, @Nullable String taskId) {
        if (agentsInfo.isEmpty()) {
            return new NoSuitableAgent(NO_AGENTS_REGISTERED);
        }
        var agent = models.routingAgent();
        var decision = models.run(agent, () -> agent.route(routingRequest(taskDescription, agentsInfo)))
                .resultOrThrow("The routing model ended without a decision for task '%s'.".formatted(taskDescription));
        var selectedAgentId = decision instanceof AgentSelected selected ? selected.agentId() : null;
        var selectedAgentName = selectedAgentId == null ? UNKNOWN_AGENT_NAME : registry.nameOf(selectedAgentId);
        logInContext(taskId, null, () -> LOG.info(
                "Routing decision for task '{}': outcome={}, selected_agent_name={}, selected_agent_id={}, justification: {}",
                taskDescription, decision.getClass().getSimpleName(), selectedAgentName,
                selectedAgentId, decision.justification()));
        return decision;
    }

    private Optional<Reservation> reserveSelected(RoutingDecision decision, String taskDescription, String taskId) {
        Optional<Reservation> reservation;
        synchronized (selectionLock) {
            reservation = availableSelectionOf(decision, taskDescription, taskId)
                    .flatMap(agentId -> registry.reserveTask(agentId, taskId).map(card -> new Reservation(agentId, card)));
        }
        reservation.ifPresent(reserved -> logInContext(taskId, reserved.agentId(), () -> LOG.info(
                "Reserved agent '{}' (ID: {}) on host '{}' for task '{}'", reserved.card().name(), reserved.agentId(),
                AgentRegistry.hostOf(reserved.card()), taskDescription)));
        return reservation;
    }

    // A selection that names no available agent is invalid and counts as a busy suitable agent, so the task keeps waiting.
    private Optional<String> availableSelectionOf(RoutingDecision decision, String taskDescription, String taskId) {
        if (!(decision instanceof AgentSelected(var agentId, var justification))) {
            return Optional.empty();
        }
        if (!registry.availableAgents().contains(agentId)) {
            if (registry.statusOf(agentId) == BUSY) {
                var name = registry.cardOf(agentId).map(AgentCard::name).orElse(agentId);
                logInContext(taskId, null, () -> LOG.info("Routing selected agent '{}' (ID: {}) for task '{}', which is busy; "
                        + "waiting for a free slot", name, agentId, taskDescription));
            } else {
                logInContext(taskId, null, () -> LOG.warn("Routing selected invalid or unavailable agent ID '{}' for task '{}': {}",
                        agentId, taskDescription, justification));
            }
            return Optional.empty();
        }
        return Optional.of(agentId);
    }

    private void waitBeforeRetry(String taskDescription) {
        sleeper.sleep(RESERVATION_RETRY_INTERVAL, "The wait for an agent to execute task '%s' was cancelled.".formatted(taskDescription));
    }

    private String availabilityOf(String agentId) {
        var status = registry.statusOf(agentId);
        return status == AVAILABLE ? "available" : "not available (%s)".formatted(status);
    }

    // Agents outside this project may publish incomplete cards, so every empty field gets a placeholder instead of failing.
    private static String describeCard(AgentCard card) {
        var skills = card.skills().isEmpty()
                ? "none declared"
                : card.skills().stream().map(AgentRouter::describeSkill).collect(joining("; "));
        return "Name: %s, Description: %s, Skills: %s".formatted(card.name(), orIfEmpty(card.description(), "none"), skills);
    }

    private static String describeSkill(AgentSkill skill) {
        return "%s: %s".formatted(orIfEmpty(skill.name(), "unnamed skill"), orIfEmpty(skill.description(), "no description"));
    }

    private static String orIfEmpty(String text, String placeholder) {
        return text.isEmpty() ? placeholder : text;
    }

    private static List<Content> routingRequest(String taskDescription, String agentsInfo) {
        return userMessageContents(ROUTING_REQUEST.formatted(taskDescription, agentsInfo));
    }

    /** The routing decision of one waiting task, taken again only when the registry the model saw changed. */
    private final class Routing {
        private final String taskDescription;
        private final String taskId;
        private @Nullable RoutingDecision decision;
        private @Nullable AgentSelected earlierSelection;
        private String routedAgentsInfo = "";
        private String lastJustification = NO_DECISION_YET;

        private Routing(String taskDescription, String taskId) {
            this.taskDescription = taskDescription;
            this.taskId = taskId;
        }

        private RoutingDecision decisionFor(String agentsInfo) {
            if (decision != null && agentsInfo.equals(routedAgentsInfo)) {
                return decision;
            }
            var routed = route(taskDescription, agentsInfo, taskId);
            routedAgentsInfo = agentsInfo;
            lastJustification = routed.justification();
            decision = keepingEarlierSelection(routed);
            if (decision instanceof NoSuitableAgent(var justification)) {
                var message = "No registered agent can execute task '%s'. Routing justification: %s".formatted(taskDescription,
                        justification);
                errors.record(message, taskId, null, null);
                throw errors.fail(NOT_FOUND, message, taskId, null, null);
            }
            return decision;
        }

        // An agent's capability does not change while a task waits for it, so a turn to "none suitable" after the agent was selected
        // once keeps that selection as long as the agent stays registered.
        private RoutingDecision keepingEarlierSelection(RoutingDecision routed) {
            return switch (routed) {
                case AgentSelected selected -> {
                    earlierSelection = selected;
                    yield selected;
                }
                case NoSuitableAgent(var justification) when earlierSelection != null && registry.contains(earlierSelection.agentId()) -> {
                    var keptSelection = earlierSelection;
                    logInContext(taskId, null, () -> LOG.warn(EARLIER_SELECTION_KEPT, taskDescription, keptSelection.agentId(),
                            justification));
                    yield keptSelection;
                }
                case NoSuitableAgent _, SuitableAgentBusy _ -> routed;
            };
        }
    }
}
