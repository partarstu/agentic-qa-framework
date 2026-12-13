// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.A2aAgentClient.A2aCallException;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer.BackgroundLoop;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static java.lang.Integer.parseInt;
import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.quaia.core.a2a.client.A2aAgentClient.cardUrlOf;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.firstInterfaceUrlOf;

/**
 * Registers the agents found on the configured hosts and ports and takes over the changed card of a known idle one, at start,
 * periodically and on request, one run at a time; the manual run also probes every registered agent, reviving the reachable broken
 * ones and removing the unreachable idle ones.
 */
@Singleton
public final class AgentDiscovery implements BackgroundLoop {
    private static final Logger LOG = LoggerFactory.getLogger(AgentDiscovery.class);
    static final Duration DISCOVERY_INTERVAL = Duration.ofSeconds(300);
    static final Duration CARD_TIMEOUT = Duration.ofSeconds(120);
    static final Duration REACHABILITY_TIMEOUT = Duration.ofSeconds(10);
    static final String NOT_CONFIGURED_MESSAGE =
            "Agent discovery is not configured: set AGENT_DISCOVERY_HOSTS and AGENT_DISCOVERY_PORTS.";
    private static final String INCOMPLETE_CONFIGURATION =
            "Agent discovery configuration is incomplete. Please set both AGENT_DISCOVERY_HOSTS and AGENT_DISCOVERY_PORTS.";
    private static final String INVALID_PORT_RANGE =
            "Invalid port range format for AGENT_DISCOVERY_PORTS: '{}'. Expected a port or a range 'start-end', e.g., '8001' or '8001-8010'.";
    private static final String PORT_SEPARATOR = "-";

    private final OrchestratorConfig config;
    private final AgentRegistry registry;
    private final A2aAgentClient a2aClient;
    private final ErrorRecorder errors;
    private final Duration interval;
    private final ReentrantLock runLock = new ReentrantLock();
    private final ScheduledExecutorService scheduler =
            newSingleThreadScheduledExecutor(Thread.ofPlatform().name("agent-discovery").daemon().factory());

    @Inject
    AgentDiscovery(@NotNull OrchestratorConfig config, @NotNull AgentRegistry registry, @NotNull A2aAgentClient a2aClient,
                   @NotNull ErrorRecorder errors) {
        this(config, registry, a2aClient, errors, DISCOVERY_INTERVAL);
    }

    AgentDiscovery(OrchestratorConfig config, AgentRegistry registry, A2aAgentClient a2aClient, ErrorRecorder errors, Duration interval) {
        this.config = config;
        this.registry = registry;
        this.a2aClient = a2aClient;
        this.errors = errors;
        this.interval = interval;
    }

    /** Runs the first discovery before it returns, then one after each interval. */
    @Override
    public void start() {
        LOG.info("Starting initial agent discovery...");
        try {
            discover();
            LOG.info("Initial agent discovery finished.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("The initial agent discovery was interrupted", e);
        } catch (RuntimeException | Error e) {
            errors.record("Initial agent discovery failed: %s".formatted(errorMessageOf(e)), null, null, e);
            rethrowError(e);
        }
        scheduler.scheduleWithFixedDelay(this::discoverPeriodically, interval.toNanos(), interval.toNanos(), NANOSECONDS);
    }

    /** Stops the periodic runs, interrupting a run in progress, and waits until it has stopped. */
    @Override
    public void close() {
        scheduler.shutdownNow();
        scheduler.close();
    }

    /**
     * Registers the new agents, then probes every registered agent: a reachable broken one becomes available again, an unreachable one
     * is removed unless it runs a task, and an agent whose card has no interface counts as unreachable.
     *
     * @throws org.quaia.core.JavalinAppFactory.HttpFailure with status 500, recorded as an error, when the run fails
     */
    public @NotNull DiscoveryReport runManually() {
        try {
            runLock.lockInterruptibly();
            try {
                return discoverAndProbe();
            } finally {
                runLock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("The manual agent discovery was interrupted", e);
        } catch (RuntimeException | Error e) {
            var message = "Manual agent discovery failed: %s".formatted(errorMessageOf(e));
            var failure = errors.fail(INTERNAL_SERVER_ERROR, message, null, null, e);
            rethrowError(e);
            throw failure;
        }
    }

    /** Registers the new agents found on the candidates and refreshes the changed cards of known idle ones; false when not configured. */
    boolean discover() throws InterruptedException {
        runLock.lockInterruptibly();
        try {
            return discoverNewAgents();
        } finally {
            runLock.unlock();
        }
    }

    /** Every host of the configured list with every port of the configured range, each once; none when the discovery is not configured. */
    @NotNull List<String> candidates() {
        var hosts = config.getAgentDiscoveryHosts();
        var ports = config.getAgentDiscoveryPorts();
        if (hosts.isEmpty() || ports.isEmpty()) {
            LOG.info(INCOMPLETE_CONFIGURATION);
            return List.of();
        }
        var portRange = portRangeOf(ports);
        if (portRange.isEmpty()) {
            LOG.error(INVALID_PORT_RANGE, ports);
            return List.of();
        }
        var urls = new LinkedHashSet<String>();
        for (var host : hosts) {
            for (long port = portRange.get().first(); port <= portRange.get().last(); port++) {
                urls.add("%s:%d".formatted(host, port));
            }
        }
        if (urls.isEmpty()) {
            LOG.warn("No agent URLs were generated for discovery.");
        }
        return List.copyOf(urls);
    }

    /** The card the agent serves at the URL, or nothing after logging why it could not be fetched. */
    @NotNull Optional<AgentCard> fetchCard(@NotNull String url) throws InterruptedException {
        var cardUrl = cardUrlOf(url);
        LOG.info("Attempting to retrieve agent card from {}", cardUrl);
        try {
            var card = a2aClient.fetchCard(url, Map.of(), CARD_TIMEOUT);
            LOG.info("Successfully retrieved and registered the agent card for '{}'.", card.name());
            return Optional.of(card);
        } catch (TimeoutException | A2aCallException e) {
            LOG.warn("Could not retrieve agent card from {}. Error: {}", cardUrl, e.getMessage());
            return Optional.empty();
        }
    }

    /** Whether each agent answers its card request at its URL, probed all at once, in the order of the agents. */
    @NotNull Map<String, Boolean> reachabilityOf(@NotNull SequencedMap<String, String> urlsByAgent) throws InterruptedException {
        var agentIds = List.copyOf(urlsByAgent.keySet());
        var probes = agentIds.stream()
                .<Callable<Boolean>>map(agentId -> () -> a2aClient.isReachable(urlsByAgent.get(agentId), REACHABILITY_TIMEOUT))
                .toList();
        var answers = allAtOnce(probes);
        var reachability = new LinkedHashMap<String, Boolean>();
        for (int index = 0; index < agentIds.size(); index++) {
            reachability.put(agentIds.get(index), answers.get(index));
        }
        return reachability;
    }

    /** One periodic run, which records its failure as an error. */
    void discoverPeriodically() {
        try {
            LOG.info("Starting periodic agent discovery...");
            discover();
            LOG.info("Periodic agent discovery finished.");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            errors.record("An error occurred during periodic agent discovery: %s".formatted(errorMessageOf(e)), null, null, e);
            rethrowError(e);
        }
    }

    private boolean discoverNewAgents() throws InterruptedException {
        var candidates = candidates();
        if (candidates.isEmpty()) {
            return false;
        }
        allAtOnce(candidates.stream().<Callable<Boolean>>map(url -> () -> registerOrRefreshAgentAt(url)).toList());
        return true;
    }

    // A known agent's card is read again too, because an agent restarted in another mode keeps its URL but changes its card
    private boolean registerOrRefreshAgentAt(String url) throws InterruptedException {
        var knownAgentId = registry.agentIdByUrl(url);
        var fetchedCard = fetchCard(url);
        if (fetchedCard.isEmpty()) {
            return false;
        }
        var advertisedUrl = firstInterfaceUrlOf(fetchedCard.get());
        if (advertisedUrl.isEmpty()) {
            LOG.warn("The agent card from {} declares no interface, so the agent is not registered.", url);
            return false;
        }
        var card = fetchedCard.get();
        if (!advertisedUrl.get().equals(url)) {
            card = reachedAt(card, url);
            LOG.info("Rewrote advertised agent URL {} to reached URL {}.", advertisedUrl.get(), url);
        }
        if (knownAgentId.isPresent()) {
            return refreshCard(knownAgentId.get(), card);
        }
        var agentId = registry.registerOrRefresh(url, card);
        LOG.info("Discovered and registered agent {} with URL: {}", agentId, url);
        return true;
    }

    private boolean refreshCard(String agentId, AgentCard card) {
        boolean refreshed = registry.refreshCardUnlessBusy(agentId, card);
        if (refreshed) {
            LOG.info("The card of agent {} changed; registered '{}' version {}.", agentId, card.name(), card.version());
        }
        return refreshed;
    }

    private DiscoveryReport discoverAndProbe() throws InterruptedException {
        if (!discoverNewAgents()) {
            return new DiscoveryReport(NOT_CONFIGURED_MESSAGE, 0, 0);
        }
        var cards = registry.allCards();
        var urlsByAgent = new LinkedHashMap<String, String>();
        for (var entry : cards.entrySet()) {
            var url = firstInterfaceUrlOf(entry.getValue());
            if (url.isPresent()) {
                urlsByAgent.put(entry.getKey(), url.get());
            }
        }
        var reachability = reachabilityOf(urlsByAgent);
        int reachable = 0;
        int removed = 0;
        for (var agentId : cards.keySet()) {
            if (reachability.getOrDefault(agentId, false)) {
                reachable++;
                reviveIfBroken(agentId);
            } else if (registry.removeUnlessBusy(agentId)) {
                removed++;
                LOG.info("Removed unreachable agent {}.", agentId);
            }
        }
        return new DiscoveryReport("%d agents reachable, %d unreachable agents removed".formatted(reachable, removed), reachable, removed);
    }

    private void reviveIfBroken(String agentId) {
        if (registry.statusOf(agentId) == BROKEN) {
            registry.updateStatus(agentId, AVAILABLE);
            LOG.info("Agent {} is reachable again; marked AVAILABLE.", agentId);
        }
    }

    // The card is rebuilt from every field, so that nothing but its first interface's URL changes.
    private static AgentCard reachedAt(AgentCard card, String url) {
        var interfaces = new ArrayList<>(card.supportedInterfaces());
        var advertised = interfaces.getFirst();
        interfaces.set(0, new AgentInterface(advertised.protocolBinding(), url, advertised.tenant(), advertised.protocolVersion()));
        return new AgentCard(card.name(), card.description(), card.provider(), card.version(), card.documentationUrl(), card.capabilities(),
                card.defaultInputModes(), card.defaultOutputModes(), card.skills(), card.securitySchemes(), card.securityRequirements(),
                card.iconUrl(), interfaces, card.signatures(), card.url(), card.preferredTransport(), card.additionalInterfaces());
    }

    private static Optional<PortRange> portRangeOf(String ports) {
        var bounds = ports.split(PORT_SEPARATOR, -1);
        if (bounds.length > 2) {
            return Optional.empty();
        }
        try {
            return Optional.of(new PortRange(parseInt(bounds[0].strip()), parseInt(bounds[bounds.length - 1].strip())));
        } catch (NumberFormatException _) {
            return Optional.empty();
        }
    }

    private static <T> List<T> allAtOnce(List<Callable<T>> calls) throws InterruptedException {
        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<T>(calls.size());
            for (var call : executor.invokeAll(calls)) {
                results.add(resultOf(call));
            }
            return results;
        }
    }

    private static <T> T resultOf(Future<T> call) {
        if (call.state() == Future.State.FAILED) {
            switch (call.exceptionNow()) {
                case RuntimeException failure -> throw failure;
                case Error error -> throw error;
                case Throwable failure -> throw new IllegalStateException(failure);
            }
        }
        return call.resultNow();
    }

    private static void rethrowError(Throwable failure) {
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private record PortRange(long first, long last) {
    }

    /** What a manual discovery run found: its summary and how many registered agents answered and how many unreachable ones it removed. */
    public record DiscoveryReport(@NotNull String message, int reachable, int removed) {
    }
}
