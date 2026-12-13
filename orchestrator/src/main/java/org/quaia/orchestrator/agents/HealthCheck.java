// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.orchestrator.OrchestratorServer.BackgroundLoop;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.concurrent.ScheduledExecutorService;

import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.firstInterfaceUrlOf;

/** Checks after each interval that the idle available agents still answer, and hands those that do not to the recovery as offline. */
@Singleton
public final class HealthCheck implements BackgroundLoop {
    private static final Logger LOG = LoggerFactory.getLogger(HealthCheck.class);
    static final Duration CHECK_INTERVAL = Duration.ofSeconds(60);

    private final AgentRegistry registry;
    private final AgentDiscovery discovery;
    private final AgentRecovery recovery;
    private final ErrorRecorder errors;
    private final Duration interval;
    private final ScheduledExecutorService scheduler =
            newSingleThreadScheduledExecutor(Thread.ofPlatform().name("agent-health-check").daemon().factory());

    @Inject
    HealthCheck(@NotNull AgentRegistry registry, @NotNull AgentDiscovery discovery, @NotNull AgentRecovery recovery,
                @NotNull ErrorRecorder errors) {
        this(registry, discovery, recovery, errors, CHECK_INTERVAL);
    }

    HealthCheck(AgentRegistry registry, AgentDiscovery discovery, AgentRecovery recovery, ErrorRecorder errors, Duration interval) {
        this.registry = registry;
        this.discovery = discovery;
        this.recovery = recovery;
        this.errors = errors;
        this.interval = interval;
    }

    @Override
    public void start() {
        scheduler.scheduleWithFixedDelay(this::checkPeriodically, interval.toNanos(), interval.toNanos(), NANOSECONDS);
    }

    /** Stops the periodic checks, interrupting a check in progress, and waits until it has stopped. */
    @Override
    public void close() {
        scheduler.shutdownNow();
        scheduler.close();
    }

    /** Marks every idle available agent with an interface that does not answer, and is still idle then, broken (offline) and queues it. */
    void checkAgents() throws InterruptedException {
        var urlsByAgent = new LinkedHashMap<String, String>();
        for (var entry : registry.allCards().entrySet()) {
            var url = firstInterfaceUrlOf(entry.getValue());
            if (isIdle(entry.getKey()) && url.isPresent()) {
                urlsByAgent.put(entry.getKey(), url.get());
            }
        }
        var reachability = discovery.reachabilityOf(urlsByAgent);
        for (var entry : reachability.entrySet()) {
            var agentId = entry.getKey();
            // Checking idleness again keeps an agent that started a task during the probe from being marked broken.
            if (!entry.getValue() && registry.markOfflineIfIdle(agentId)) {
                LOG.warn("Health check: agent {} at {} is unreachable. Marking BROKEN (OFFLINE).", agentId, urlsByAgent.get(agentId));
                recovery.enqueue(agentId);
            }
        }
    }

    /** One periodic check, which records its failure as an error. */
    void checkPeriodically() {
        try {
            checkAgents();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            errors.record("An error occurred during periodic agent health check: %s".formatted(errorMessageOf(e)), null, null, e);
            if (e instanceof Error error) {
                throw error;
            }
        }
    }

    private boolean isIdle(String agentId) {
        return registry.statusOf(agentId) == AVAILABLE && registry.runningTasksOf(agentId).isEmpty();
    }
}
