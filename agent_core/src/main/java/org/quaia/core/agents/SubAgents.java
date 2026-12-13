// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.agents;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.a2a.TaskTokenUsage;
import org.quaia.core.agents.AgentServiceDefaults.AgentDescription;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.tools.InheritanceAwareToolProvider;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.quaia.core.agents.AgentServiceDefaults.subAgentBuilder;

/** Builds the sub-agents of an agent or a service on its model, and runs one call of a sub-agent as a budget task of its own. */
public final class SubAgents {
    private static final Logger LOG = LoggerFactory.getLogger(SubAgents.class);
    private static final String RUN_ID = "sub-agent-run-%s";

    private final BudgetManager budgetManager;
    private final String modelName;
    private final RetryPolicy toolRetryPolicy;
    private final Map<String, Integer> maxRetriesByToolName;

    /** @param toolRetryPolicy how often a failing tool of a sub-agent may be called again in a row */
    public SubAgents(@NotNull BudgetManager budgetManager, @NotNull String modelName, @NotNull RetryPolicy toolRetryPolicy) {
        this(budgetManager, modelName, toolRetryPolicy, Map.of());
    }

    /** Sub-agents whose tools named in the map may each fail their own number of times in a row instead of the policy's. */
    public SubAgents(@NotNull BudgetManager budgetManager, @NotNull String modelName, @NotNull RetryPolicy toolRetryPolicy,
                     @NotNull Map<String, Integer> maxRetriesByToolName) {
        this.budgetManager = budgetManager;
        this.modelName = modelName;
        this.toolRetryPolicy = toolRetryPolicy;
        this.maxRetriesByToolName = Map.copyOf(maxRetriesByToolName);
    }

    /**
     * A builder of the operation's sub-agent on the chat model with its own tools, whose result is returned by the {@code @Tool}
     * methods of the result tool objects when there are any, else by the plain result tool of the result type.
     */
    public <A, S extends FinalResult> @NotNull AiServices<A> builder(@NotNull Class<A> agentType, @NotNull String operation,
                                                                     @NotNull Class<S> resultType, @NotNull ChatModel chatModel,
                                                                     @NotNull String systemPrompt, @NotNull List<?> tools,
                                                                     @NotNull List<?> resultTools) {
        var description = AgentDescription.of(operation, modelName, resultType, null, tools);
        return subAgentBuilder(agentType, description, new DefaultToolErrorHandler(toolRetryPolicy, true, maxRetriesByToolName),
                chatModel, systemPrompt, new InheritanceAwareToolProvider<>(budgetManager, tools, resultTools, resultType));
    }

    /**
     * Runs one call of the sub-agent as a budget task of its own, so that the shared per-task limits apply to it alone, releases its
     * usage into the token metrics and logs the usage summary of every run the model answered, by its result or by interrupting it.
     *
     * @throws AgentInterruptedException                  when the model interrupted the run
     * @throws java.util.concurrent.CancellationException when the run failed because the calling thread was interrupted
     */
    public <T extends FinalResult> @NotNull OperationExecutionResult<T> runAsTask(@NotNull TaskTokenUsage usage,
                                                                                  @NotNull GenericAiAgent<T> agent,
                                                                                  @NotNull Supplier<Result<?>> call) {
        var runId = RUN_ID.formatted(UUID.randomUUID());
        var hasModelAnswered = false;
        try {
            var outcome = budgetManager.callInTask(runId, () -> agent.executeAndGetResult(call));
            hasModelAnswered = outcome.isSuccess();
            return outcome;
        } catch (AgentInterruptedException interruption) {
            hasModelAnswered = true;
            throw interruption;
        } finally {
            var released = usage.release(runId);
            if (hasModelAnswered) {
                logSummary(usage, released);
            }
        }
    }

    private static void logSummary(TaskTokenUsage usage, List<TokenUsageRecord> released) {
        try {
            usage.logSummary(released);
        } catch (RuntimeException e) {
            // The summary is oversight only, so a failure to compute it must never fail the run.
            LOG.debug("Could not log the token usage summary of a sub-agent run: {}", e.toString());
        }
    }
}
