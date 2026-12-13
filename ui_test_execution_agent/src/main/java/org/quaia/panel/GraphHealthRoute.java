// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import io.javalin.http.Context;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.knowledge_graph.service.GraphHealthService.GraphHealthReport;
import org.quaia.knowledge_graph.service.GraphHealthService;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Serves the knowledge graph health report on demand. A request while a check runs joins it, so the heavy check never runs twice
 * at once.
 */
@Singleton
final class GraphHealthRoute {
    private static final Logger LOG = LoggerFactory.getLogger(GraphHealthRoute.class);
    // Every query of the check is bounded by the Neo4j query timeout; this only bounds the wait of a joining request on top of it
    private static final Duration MAX_JOIN_WAIT = Duration.ofMinutes(15);
    private static final Map<String, String> UNAVAILABLE_BODY = Map.of("error", "Knowledge graph unavailable");

    private final GraphHealthService healthService;
    private final AtomicReference<CompletableFuture<GraphHealthReport>> runningCheck = new AtomicReference<>();

    GraphHealthRoute(GraphHealthService healthService) {
        this.healthService = healthService;
    }

    void handle(@NotNull Context context) {
        long startNanos = System.nanoTime();
        var ownCheck = new CompletableFuture<GraphHealthReport>();
        var joinedCheck = runningCheck.compareAndExchange(null, ownCheck);
        try {
            var report = joinedCheck == null ? runCheck(ownCheck) : joinedCheck.get(MAX_JOIN_WAIT.toMillis(), MILLISECONDS);
            // Findings carry LLM output and tool error texts, so they pass the same redaction as everything else sent to the browser
            context.json(PanelJson.redactedTree(report));
            LOG.info("Graph health check served: {} categories, {} findings, {} ms, {}", report.categories().size(),
                    report.totalFindings(), Duration.ofNanos(System.nanoTime() - startNanos).toMillis(),
                    joinedCheck == null ? "started" : "joined");
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.error("The knowledge graph health check failed", e);
            context.status(SERVICE_UNAVAILABLE).json(UNAVAILABLE_BODY);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            context.status(SERVICE_UNAVAILABLE).json(UNAVAILABLE_BODY);
        }
    }

    private GraphHealthReport runCheck(CompletableFuture<GraphHealthReport> ownCheck) {
        try {
            var report = healthService.runFullHealthCheck();
            ownCheck.complete(report);
            return report;
        } catch (RuntimeException e) {
            ownCheck.completeExceptionally(e);
            throw e;
        } finally {
            runningCheck.compareAndSet(ownCheck, null);
        }
    }
}
