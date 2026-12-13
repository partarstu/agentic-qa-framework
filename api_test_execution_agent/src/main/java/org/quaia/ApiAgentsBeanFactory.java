// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import org.quaia.agents.ApiPreconditionActionAgent;
import org.quaia.agents.ApiTestStepActionAgent;
import org.quaia.core.agents.AgentServiceDefaults.AgentDescription;
import org.quaia.core.dto.VerificationExecutionResult;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.tools.InheritanceAwareToolProvider;
import org.quaia.tools.ApiAssertionTools;
import org.quaia.tools.ApiRequestTools;
import org.quaia.core.tools.TestContextDataTools;

import java.util.List;

import static org.quaia.core.agents.AgentServiceDefaults.subAgentBuilder;
import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

/**
 * DI-managed factory that creates request-scoped API agent instances.
 * Each create* method produces a fresh agent instance intended for use within a single request.
 */
@ApiAgentRequestScope
@Factory
class ApiAgentsBeanFactory {
    private final ModelFactory modelFactory;
    private final ApiTestAgentConfig config;
    private final BudgetManager budgetManager;

    ApiAgentsBeanFactory(ModelFactory modelFactory, ApiTestAgentConfig config, BudgetManager budgetManager) {
        this.modelFactory = modelFactory;
        this.config = config;
        this.budgetManager = budgetManager;
    }

    @Bean
    ApiTestStepActionAgent testStepAgent(ApiRequestTools requestTools, ApiAssertionTools assertionTools,
                                                     TestContextDataTools dataTools) {
        var model = modelFactory.getModel("execute_test_step", config.getTestStepActionAgentModel(),
                config.models().subAgentSettings(config.getTestStepActionAgentModel()));
        var prompt = loadSystemPrompt(config, "test_step/executor", config.getTestStepActionAgentPromptVersion(), "test_step_action_prompt.md");
        var tools = List.of(requestTools, assertionTools, dataTools);
        var agent = AgentDescription.of("execute_test_step", config.getTestStepActionAgentModel(), VerificationExecutionResult.class,
                null, tools);
        return subAgentBuilder(ApiTestStepActionAgent.class, agent, actionErrorHandler(), model.chatModel(), prompt,
                new InheritanceAwareToolProvider<>(budgetManager, tools, VerificationExecutionResult.class))
                .maxToolCallingRoundTrips(config.budgets().toolCallsBudget())
                .build();
    }

    @Bean
    ApiPreconditionActionAgent preconditionAgent(ApiRequestTools requestTools, ApiAssertionTools assertionTools,
                                                             TestContextDataTools dataTools) {
        var model = modelFactory.getModel("execute_precondition", config.getPreconditionActionAgentModel(),
                config.models().subAgentSettings(config.getPreconditionActionAgentModel()));
        var prompt = loadSystemPrompt(config, "precondition/executor", config.getPreconditionAgentPromptVersion(), "precondition_execution_prompt.md");
        var tools = List.of(requestTools, assertionTools, dataTools);
        var agent = AgentDescription.of("execute_precondition", config.getPreconditionActionAgentModel(),
                VerificationExecutionResult.class, null, tools);
        return subAgentBuilder(ApiPreconditionActionAgent.class, agent, actionErrorHandler(), model.chatModel(), prompt,
                new InheritanceAwareToolProvider<>(budgetManager, tools, VerificationExecutionResult.class))
                .maxToolCallingRoundTrips(config.budgets().toolCallsBudget())
                .build();
    }

    private DefaultToolErrorHandler actionErrorHandler() {
        return new DefaultToolErrorHandler(config.getActionRetryPolicy());
    }
}
