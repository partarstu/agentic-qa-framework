// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.a2a;

import io.javalin.config.JavalinConfig;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.InboundCredentialCheck.Refusal;
import org.quaia.core.a2a.AgentExecutionResource;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;

import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.quaia.core.InboundCredentialCheck.internalServiceKey;

/** The routes of the delegation agent: its A2A endpoint and its card, both admitted only with the internal service key. */
@Singleton
final class DelegationRoutes implements RouteGroup {
    static final String DELEGATION_PATH = "/a2a";

    private final Provider<AgentExecutionResource> agentExecutions;
    private final OrchestratorConfig config;

    // A provider, since the resource builds its request handler from the executor and the card, which exist only once the scope is wired.
    @Inject
    DelegationRoutes(@NotNull Provider<AgentExecutionResource> agentExecutions, @NotNull OrchestratorConfig config) {
        this.agentExecutions = agentExecutions;
        this.config = config;
    }

    @Override
    public void register(@NotNull JavalinConfig javalin) {
        var keyCheck = internalServiceKey(config, new Refusal(SERVICE_UNAVAILABLE, "Server authentication is not configured.",
                "INTERNAL_SERVICE_API_KEY is not configured; rejecting a request to the delegation endpoint."));
        var agentExecution = agentExecutions.get();
        javalin.routes.before(DELEGATION_PATH, keyCheck);
        javalin.routes.before("%s/*".formatted(DELEGATION_PATH), keyCheck);
        javalin.routes.post(DELEGATION_PATH, agentExecution::handle);
        javalin.routes.get("%s/.well-known/agent-card.json".formatted(DELEGATION_PATH), agentExecution::getAgentCard);
    }
}
