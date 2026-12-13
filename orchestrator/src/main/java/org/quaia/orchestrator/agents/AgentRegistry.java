// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.quaia.core.a2a.AgentCardProducer.TASK_CAPACITY_EXTENSION_URI;
import static org.quaia.core.a2a.AgentCardProducer.TASK_CAPACITY_PARAM;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;

/**
 * The discovered agents with their cards, statuses and running tasks; an agent is {@link AgentStatus#BUSY} while its running tasks
 * reach the capacity its card declares. Safe for concurrent use: every read and change holds the registry's lock.
 */
@Singleton
public final class AgentRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRegistry.class);
    private static final int DEFAULT_TASK_CAPACITY = 1;
    // A card is external input, so the capacity it declares is capped.
    private static final int MAX_TASK_CAPACITY = 32;
    private static final String UNKNOWN_NAME = "Unknown";
    private static final String UNKNOWN_HOST = "unknown";
    private static final Pattern NETWORK_LOCATION = Pattern.compile("^(?:[A-Za-z][A-Za-z0-9+.\\-]*:)?//([^/?#]*)");

    private final Map<String, RegisteredAgent> agents = new LinkedHashMap<>();

    /** Why a broken agent is broken, and the last of its tasks that got stuck. */
    public record BrokenContext(@Nullable BrokenReason reason, @Nullable String stuckTaskId) {
    }

    private static final class RegisteredAgent {
        private final String discoveryUrl;
        private final List<String> runningTasks = new ArrayList<>();
        private final List<String> stuckTaskIds = new ArrayList<>();
        private AgentCard card;
        private int capacity;
        private AgentStatus status;
        private @Nullable BrokenReason brokenReason;

        private RegisteredAgent(String discoveryUrl) {
            this.discoveryUrl = discoveryUrl;
        }

        private AgentStatus loadStatus() {
            return runningTasks.size() >= capacity ? BUSY : AVAILABLE;
        }

        private @Nullable String lastStuckTaskId() {
            return stuckTaskIds.isEmpty() ? null : stuckTaskIds.getLast();
        }
    }

    /** Registers the card under the agent reachable at the discovery URL, keeping a known agent's id, tasks and broken status. */
    public synchronized @NotNull String registerOrRefresh(@NotNull String discoveryUrl, @NotNull AgentCard card) {
        var known = agents.entrySet().stream().filter(entry -> entry.getValue().discoveryUrl.equals(discoveryUrl)).findFirst();
        var agentId = known.map(Map.Entry::getKey).orElseGet(() -> UUID.randomUUID().toString());
        var agent = known.map(Map.Entry::getValue).orElseGet(() -> new RegisteredAgent(discoveryUrl));
        agents.putIfAbsent(agentId, agent);
        applyCard(agent, card);
        return agentId;
    }

    /**
     * Replaces the card of a known agent by a changed one, e.g. after the agent restarted in another mode, unless the agent runs a task,
     * checked under the same lock; whether the card was replaced.
     */
    public synchronized boolean refreshCardUnlessBusy(@NotNull String agentId, @NotNull AgentCard card) {
        var agent = agents.get(agentId);
        if (agent == null || !agent.runningTasks.isEmpty() || card.equals(agent.card)) {
            return false;
        }
        applyCard(agent, card);
        return true;
    }

    private static void applyCard(RegisteredAgent agent, AgentCard card) {
        agent.card = card;
        agent.capacity = capacityOf(card);
        if (agent.status != BROKEN) {
            agent.status = agent.loadStatus();
        }
    }

    /** Adds the task to an available agent's running tasks and returns its card; empty when the agent has no free slot. */
    public synchronized @NotNull Optional<AgentCard> reserveTask(@NotNull String agentId, @NotNull String taskId) {
        var agent = agents.get(agentId);
        if (agent == null || agent.status != AVAILABLE) {
            return Optional.empty();
        }
        agent.runningTasks.add(taskId);
        agent.status = agent.loadStatus();
        return Optional.of(agent.card);
    }

    /** Removes the task from the agent's running tasks, freeing its slot unless the agent is broken. */
    public synchronized void releaseTask(@NotNull String agentId, @NotNull String taskId) {
        var agent = agents.get(agentId);
        if (agent == null) {
            return;
        }
        agent.runningTasks.remove(taskId);
        if (agent.status != BROKEN) {
            agent.status = agent.loadStatus();
        }
    }

    public synchronized void updateStatus(@NotNull String agentId, @NotNull AgentStatus status) {
        updateStatus(agentId, status, null, null);
    }

    /**
     * Sets the agent's status: a broken one with its reason keeps every stuck task once, a recovered one loses its broken context and
     * becomes busy again while its remaining tasks fill its capacity; an unknown agent is ignored.
     */
    public synchronized void updateStatus(@NotNull String agentId, @NotNull AgentStatus status, @Nullable BrokenReason reason,
                                          @Nullable String stuckTaskId) {
        var agent = agents.get(agentId);
        if (agent == null) {
            return;
        }
        agent.status = status;
        if (status == BROKEN && reason != null) {
            agent.brokenReason = reason;
            // Several tasks of an agent with a capacity above one can get stuck before its recovery.
            if (stuckTaskId != null && !agent.stuckTaskIds.contains(stuckTaskId)) {
                agent.stuckTaskIds.add(stuckTaskId);
            }
        } else if (status == AVAILABLE) {
            agent.brokenReason = null;
            agent.stuckTaskIds.clear();
            agent.status = agent.loadStatus();
        }
    }

    /** Marks the agent broken (offline) only while it is available and runs no task, checked under the same lock; whether it did. */
    synchronized boolean markOfflineIfIdle(@NotNull String agentId) {
        var agent = agents.get(agentId);
        if (agent == null || agent.status != AVAILABLE || !agent.runningTasks.isEmpty()) {
            return false;
        }
        updateStatus(agentId, BROKEN, BrokenReason.OFFLINE, null);
        return true;
    }

    /** The agent's status; an unknown agent counts as broken. */
    public synchronized @NotNull AgentStatus statusOf(@NotNull String agentId) {
        var agent = agents.get(agentId);
        return agent == null ? BROKEN : agent.status;
    }

    public synchronized @NotNull BrokenContext brokenContextOf(@NotNull String agentId) {
        var agent = agents.get(agentId);
        return agent == null ? new BrokenContext(null, null) : new BrokenContext(agent.brokenReason, agent.lastStuckTaskId());
    }

    /** Every broken agent with its broken context, in the order of registration. */
    public synchronized @NotNull SequencedMap<String, BrokenContext> brokenAgents() {
        var broken = new LinkedHashMap<String, BrokenContext>();
        for (var entry : agents.entrySet()) {
            var agent = entry.getValue();
            if (agent.status == BROKEN) {
                broken.put(entry.getKey(), new BrokenContext(agent.brokenReason, agent.lastStuckTaskId()));
            }
        }
        return Collections.unmodifiableSequencedMap(broken);
    }

    public synchronized @NotNull List<String> stuckTaskIdsOf(@NotNull String agentId) {
        var agent = agents.get(agentId);
        return agent == null ? List.of() : List.copyOf(agent.stuckTaskIds);
    }

    public synchronized @NotNull List<String> runningTasksOf(@NotNull String agentId) {
        var agent = agents.get(agentId);
        return agent == null ? List.of() : List.copyOf(agent.runningTasks);
    }

    /** The tasks the agent runs at once; an unknown agent counts as one. */
    public synchronized int capacityOf(@NotNull String agentId) {
        var agent = agents.get(agentId);
        return agent == null ? DEFAULT_TASK_CAPACITY : agent.capacity;
    }

    /** The URL the discovery reached the agent at. */
    public synchronized @NotNull Optional<String> discoveryUrlOf(@NotNull String agentId) {
        return Optional.ofNullable(agents.get(agentId)).map(agent -> agent.discoveryUrl);
    }

    public synchronized void remove(@NotNull String agentId) {
        agents.remove(agentId);
    }

    /** Removes the agent unless it runs a task, checked under the same lock; whether it was removed. */
    public synchronized boolean removeUnlessBusy(@NotNull String agentId) {
        var agent = agents.get(agentId);
        if (agent == null || !agent.runningTasks.isEmpty()) {
            return false;
        }
        agents.remove(agentId);
        return true;
    }

    public synchronized @NotNull Optional<AgentCard> cardOf(@NotNull String agentId) {
        return Optional.ofNullable(agents.get(agentId)).map(agent -> agent.card);
    }

    /** The agent's name, {@code Unknown} for an unknown agent. */
    public synchronized @NotNull String nameOf(@NotNull String agentId) {
        return cardOf(agentId).map(AgentCard::name).orElse(UNKNOWN_NAME);
    }

    /** Every agent's card by its id, in the order of registration. */
    public synchronized @NotNull SequencedMap<String, AgentCard> allCards() {
        var cards = new LinkedHashMap<String, AgentCard>();
        for (var entry : agents.entrySet()) {
            cards.put(entry.getKey(), entry.getValue().card);
        }
        return Collections.unmodifiableSequencedMap(cards);
    }

    public synchronized boolean isEmpty() {
        return agents.isEmpty();
    }

    public synchronized boolean contains(@NotNull String agentId) {
        return agents.containsKey(agentId);
    }

    /** The agents that are not broken, in the order of registration. */
    public synchronized @NotNull List<String> validAgents() {
        return agentIdsWhere(agent -> agent.status != BROKEN);
    }

    /** The agents that can take a task now, in the order of registration. */
    public synchronized @NotNull List<String> availableAgents() {
        return agentIdsWhere(agent -> agent.status == AVAILABLE);
    }

    private List<String> agentIdsWhere(Predicate<RegisteredAgent> condition) {
        return agents.entrySet().stream().filter(entry -> condition.test(entry.getValue())).map(Map.Entry::getKey).toList();
    }

    /** The agent whose card's first interface has the URL. */
    public synchronized @NotNull Optional<String> agentIdByUrl(@NotNull String url) {
        return agents.entrySet().stream()
                .filter(entry -> firstInterfaceUrlOf(entry.getValue().card).filter(url::equals).isPresent())
                .map(Map.Entry::getKey)
                .findFirst();
    }

    /**
     * The tasks the card's capacity extension declares, a whole number from 1 to 32; any other declared value is logged and counts as
     * one, as does a card without the extension.
     */
    public static int capacityOf(@NotNull AgentCard card) {
        var capabilities = card.capabilities();
        List<AgentExtension> extensions = capabilities == null || capabilities.extensions() == null ? List.of() : capabilities.extensions();
        for (var extension : extensions) {
            if (!TASK_CAPACITY_EXTENSION_URI.equals(extension.uri())) {
                continue;
            }
            Object declared = extension.params() == null ? null : extension.params().get(TASK_CAPACITY_PARAM);
            if (declared instanceof Number number && isValidCapacity(number.doubleValue())) {
                return (int) number.doubleValue();
            }
            LOG.warn("Agent '{}' declares an invalid task capacity; it runs one task at a time.", card.name());
        }
        return DEFAULT_TASK_CAPACITY;
    }

    private static boolean isValidCapacity(double capacity) {
        return capacity == Math.rint(capacity) && capacity >= DEFAULT_TASK_CAPACITY && capacity <= MAX_TASK_CAPACITY;
    }

    /** The host name of the card's first interface, in lower case, for the log lines that name the machine an agent runs on. */
    public static @NotNull String hostOf(@Nullable AgentCard card) {
        return firstInterfaceUrlOf(card).flatMap(AgentRegistry::hostNameOf).orElse(UNKNOWN_HOST);
    }

    public static @NotNull Optional<String> firstInterfaceUrlOf(@Nullable AgentCard card) {
        if (card == null || card.supportedInterfaces() == null || card.supportedInterfaces().isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(card.supportedInterfaces().getFirst().url());
    }

    // Read by hand, because java.net.URI gives no host for the underscore names of the compose services.
    private static Optional<String> hostNameOf(String url) {
        var networkLocation = NETWORK_LOCATION.matcher(url);
        if (!networkLocation.find()) {
            return Optional.empty();
        }
        var hostAndPort = networkLocation.group(1).substring(networkLocation.group(1).lastIndexOf('@') + 1);
        String host;
        if (hostAndPort.startsWith("[")) {
            var closing = hostAndPort.indexOf(']');
            host = closing < 0 ? hostAndPort.substring(1) : hostAndPort.substring(1, closing);
        } else {
            var colon = hostAndPort.indexOf(':');
            host = colon < 0 ? hostAndPort : hostAndPort.substring(0, colon);
        }
        return host.isEmpty() ? Optional.empty() : Optional.of(host.toLowerCase(Locale.ROOT));
    }

    /** Whether a registered agent can take a task now. */
    public enum AgentStatus {
        AVAILABLE, BUSY, BROKEN
    }

    /** Why an agent is {@link AgentStatus#BROKEN}: it was unreachable, or it is reachable but a task of it timed out or got stuck. */
    public enum BrokenReason {
        OFFLINE, TASK_STUCK
    }
}
