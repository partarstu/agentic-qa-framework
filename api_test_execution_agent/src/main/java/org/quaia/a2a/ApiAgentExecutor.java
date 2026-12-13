// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.quaia.ApiTestAgent;
import org.quaia.ApiAgentRequestScopeFactory;
import org.quaia.ApiTestAgentConfig;
import org.quaia.core.a2a.AbstractAgentExecutor;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.telemetry.GenAiMetrics;

@Singleton
public class ApiAgentExecutor extends AbstractAgentExecutor {
    private final ApiAgentRequestScopeFactory requestScopeFactory;

    public ApiAgentExecutor(ApiAgentRequestScopeFactory requestScopeFactory, BudgetManager budgetManager, GenAiMetrics metrics,
                            AgentCard agentCard, ApiTestAgentConfig config) {
        super(budgetManager, metrics, agentCard.name(), config);
        this.requestScopeFactory = requestScopeFactory;
    }

    @Override
    protected @NotNull TestExecutionResult executeTestCase(@NotNull TestCase testCase, @NotNull StreamingEventEmitter eventEmitter) {
        try (var requestScope = requestScopeFactory.create(eventEmitter)) {
            return requestScope.get(ApiTestAgent.class).executeTestCase(testCase);
        }
    }
}
