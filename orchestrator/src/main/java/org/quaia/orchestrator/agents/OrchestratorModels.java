// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.Result;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.a2a.TaskTokenUsage;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.agents.SubAgents;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.MultiRoutingAgent.SelectedAgents;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision;

import java.util.List;
import java.util.function.Supplier;

import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

/**
 * The orchestrator's model agents on the configured model, each call of one run as a budget task of its own whose token usage is
 * logged and recorded as token metrics; thread-safe.
 */
@Singleton
final class OrchestratorModels {
    static final String ROUTING_OPERATION = "select_agent";
    static final String MULTI_ROUTING_OPERATION = "select_agents";
    private static final String PROMPT_PATH = "orchestrator/%s";

    private final OrchestratorConfig config;
    private final SubAgents subAgents;
    private final TaskTokenUsage usage;
    private final RoutingAgent routingAgent;
    private final MultiRoutingAgent multiRoutingAgent;

    @Inject
    OrchestratorModels(@NotNull OrchestratorConfig config, @NotNull ModelFactory modelFactory, @NotNull BudgetManager budgetManager,
                       @NotNull GenAiMetrics metrics) {
        this.config = config;
        this.subAgents = new SubAgents(budgetManager, config.getModelName(), config.getToolRetryPolicy());
        var telemetry = config.telemetry();
        this.usage = new TaskTokenUsage(budgetManager, metrics, telemetry.serviceName(), config.getModelName(), telemetry.modelPricing());
        this.routingAgent = agent(RoutingAgent.class, "Discovery Agent", RoutingDecision.class, modelOf(modelFactory, ROUTING_OPERATION),
                prompt("routing", config.getAgentPromptVersion(), "routing_prompt.md"));
        this.multiRoutingAgent = agent(MultiRoutingAgent.class, "Multi-Discovery Agent", SelectedAgents.class,
                modelOf(modelFactory, MULTI_ROUTING_OPERATION),
                prompt("multi_routing", config.getMultiRoutingAgentPromptVersion(), "multi_routing_prompt.md"));
    }

    @NotNull RoutingAgent routingAgent() {
        return routingAgent;
    }

    @NotNull MultiRoutingAgent multiRoutingAgent() {
        return multiRoutingAgent;
    }

    /**
     * Runs one call of the agent as a budget task of its own, so that the shared per-task limits apply to it alone.
     *
     * @throws AgentInterruptedException                  when the model interrupted the run
     * @throws java.util.concurrent.CancellationException when the run failed because the calling thread was interrupted
     */
    <T extends FinalResult> @NotNull OperationExecutionResult<T> run(@NotNull GenericAiAgent<T> agent,
                                                                     @NotNull Supplier<Result<?>> call) {
        return subAgents.runAsTask(usage, agent, call);
    }

    private ChatModel modelOf(ModelFactory modelFactory, String operation) {
        return modelFactory.getModel(operation, config.getModelName(), config.getAgentModelSettings()).chatModel();
    }

    private String prompt(String agentDirectory, String version, String fileName) {
        return loadSystemPrompt(config, PROMPT_PATH.formatted(agentDirectory), version, fileName);
    }

    private <A, R extends FinalResult> A agent(Class<A> agentType, String name, Class<R> resultType, ChatModel chatModel, String prompt) {
        return subAgents.builder(agentType, name, resultType, chatModel, prompt, List.of(), List.of()).build();
    }
}
