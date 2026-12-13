// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer.BackgroundLoop;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;

import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.quaia.core.utils.CommonUtils.quotedList;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.OFFLINE;
import static org.quaia.orchestrator.agents.AgentRegistry.firstInterfaceUrlOf;
import static org.quaia.orchestrator.agents.AgentRouter.TASK_EXECUTION_TIMEOUT;

/**
 * Recovers the broken agents queued for it, one check at a time on one scheduler thread: an agent whose card answers again, or whose
 * stuck tasks are all cancelled, becomes available; one not recovered yet is checked again after the retry delay, without holding up the
 * others, until a day after it was first queued.
 */
@Singleton
public final class AgentRecovery implements BackgroundLoop {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRecovery.class);
    static final Duration RECOVERY_LIMIT = Duration.ofHours(24);
    static final Duration RETRY_DELAY = Duration.ofSeconds(60);
    // A cancel may take as long as the orchestrator gives a task to finish.
    static final Duration CANCEL_TIMEOUT = TASK_EXECUTION_TIMEOUT;

    // The agents queued and not checked yet, in their order; before the start their checks are not scheduled yet.
    private final List<QueuedAgent> waiting = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService scheduler =
            newSingleThreadScheduledExecutor(Thread.ofPlatform().name("agent-recovery").daemon().factory());
    private final OrchestratorConfig config;
    private final AgentRegistry registry;
    private final AgentDiscovery discovery;
    private final A2aAgentClient a2aClient;
    private final InstantSource clock;
    private final Duration retryDelay;
    private boolean isStarted;

    @Inject
    AgentRecovery(@NotNull OrchestratorConfig config, @NotNull AgentRegistry registry, @NotNull AgentDiscovery discovery,
                  @NotNull A2aAgentClient a2aClient) {
        this(config, registry, discovery, a2aClient, InstantSource.system(), RETRY_DELAY);
    }

    AgentRecovery(OrchestratorConfig config, AgentRegistry registry, AgentDiscovery discovery, A2aAgentClient a2aClient,
                  InstantSource clock, Duration retryDelay) {
        this.config = config;
        this.registry = registry;
        this.discovery = discovery;
        this.a2aClient = a2aClient;
        this.clock = clock;
        this.retryDelay = retryDelay;
    }

    /** Queues the broken agent for recovery, which gives up a day from now. */
    public void enqueue(@NotNull String agentId) {
        queue(new QueuedAgent(agentId, clock.instant()), Duration.ZERO);
    }

    /** Schedules the checks of the agents queued so far and of every agent queued from now on. */
    @Override
    public synchronized void start() {
        LOG.info("Starting broken agent recovery task.");
        isStarted = true;
        waiting.forEach(queued -> schedule(queued, Duration.ZERO));
    }

    /** Stops the checks, interrupting a check in progress, and waits until it has stopped. */
    @Override
    public void close() {
        scheduler.shutdownNow();
        scheduler.close();
    }

    /** Checks the agent queued first now, as its scheduled check would, passing every failure of the check on. */
    void recoverNext() throws InterruptedException {
        var next = waiting.getFirst();
        waiting.remove(next);
        check(next);
    }

    /** The agents waiting for their check, in the order they were queued. */
    @NotNull List<String> queuedAgentIds() {
        return waiting.stream().map(QueuedAgent::agentId).toList();
    }

    private synchronized void queue(QueuedAgent queued, Duration delay) {
        waiting.add(queued);
        if (isStarted) {
            schedule(queued, delay);
        }
    }

    private void schedule(QueuedAgent queued, Duration delay) {
        if (!scheduler.isShutdown()) {
            scheduler.schedule(() -> runScheduledCheck(queued), delay.toNanos(), NANOSECONDS);
        }
    }

    // An error ends every recovery, as it would end a worker that checks the agents one after another.
    private void runScheduledCheck(QueuedAgent queued) {
        if (!waiting.remove(queued)) {
            return;
        }
        try {
            check(queued);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            LOG.error("Error in broken agent recovery task.", e);
            if (e instanceof Error error) {
                scheduler.shutdownNow();
                throw error;
            }
        }
    }

    private void check(QueuedAgent queued) throws InterruptedException {
        if (!isSettled(queued)) {
            LOG.info("Agent {} not recovered yet. Will retry in 60 seconds.", queued.agentId());
            queue(queued, retryDelay);
        }
    }

    // Settled means recovered or given up; an agent that is not settled is checked again.
    private boolean isSettled(QueuedAgent queued) throws InterruptedException {
        var agentId = queued.agentId();
        if (Duration.between(queued.queuedAt(), clock.instant()).compareTo(RECOVERY_LIMIT) > 0) {
            LOG.warn("Gave up recovering agent {} after 24 hours.", agentId);
            return true;
        }
        var reason = registry.brokenContextOf(agentId).reason();
        var card = registry.cardOf(agentId);
        if (card.isEmpty()) {
            LOG.warn("Agent {} no longer has a registered card. Skipping recovery.", agentId);
            return true;
        }
        LOG.info("Attempting to recover agent {} (reason: {})...", agentId, reason);
        if (isRecovered(agentId, card.get(), reason)) {
            LOG.info("Agent {} successfully recovered. Marking AVAILABLE.", agentId);
            registry.updateStatus(agentId, AVAILABLE);
            return true;
        }
        return false;
    }

    private boolean isRecovered(String agentId, AgentCard card, @Nullable BrokenReason reason) throws InterruptedException {
        return switch (reason) {
            case OFFLINE -> isBackOnline(agentId, card);
            case TASK_STUCK -> isFreedOfStuckTasks(agentId, card);
            case null -> {
                var responsive = answers(agentId, card);
                if (responsive) {
                    LOG.info("Agent {} is responsive.", agentId);
                }
                yield responsive;
            }
        };
    }

    private boolean isBackOnline(String agentId, AgentCard card) throws InterruptedException {
        if (answers(agentId, card)) {
            LOG.info("Agent {} is back online.", agentId);
            return true;
        }
        LOG.debug("Agent {} is still offline.", agentId);
        return false;
    }

    private boolean isFreedOfStuckTasks(String agentId, AgentCard card) throws InterruptedException {
        var stuckTaskIds = registry.stuckTaskIdsOf(agentId);
        if (stuckTaskIds.isEmpty()) {
            var responsive = answers(agentId, card);
            if (responsive) {
                LOG.info("Agent {} is responsive (no task ID to cancel).", agentId);
            }
            return responsive;
        }
        if (cancelsEvery(card, stuckTaskIds)) {
            LOG.info("Successfully cancelled stuck tasks {} on agent {}.", quotedList(stuckTaskIds), agentId);
            return true;
        }
        if (answers(agentId, card)) {
            LOG.warn("Could not cancel all of the tasks {} on agent {}, but agent is responsive. Marking as available anyway.",
                    quotedList(stuckTaskIds), agentId);
            return true;
        }
        LOG.warn("Agent {} is no longer reachable. Updating to OFFLINE.", agentId);
        registry.updateStatus(agentId, BROKEN, OFFLINE, null);
        return false;
    }

    private boolean cancelsEvery(AgentCard card, List<String> taskIds) throws InterruptedException {
        boolean allCancelled = true;
        for (var taskId : taskIds) {
            allCancelled &= a2aClient.cancel(card, taskId, config.getAgentAuthHeaders(), CANCEL_TIMEOUT);
        }
        return allCancelled;
    }

    private boolean answers(String agentId, AgentCard card) throws InterruptedException {
        var url = firstInterfaceUrlOf(card)
                .orElseThrow(() -> new IllegalStateException("The card of agent %s declares no interface".formatted(agentId)));
        return discovery.fetchCard(url).isPresent();
    }

    private record QueuedAgent(String agentId, Instant queuedAt) {
    }
}
