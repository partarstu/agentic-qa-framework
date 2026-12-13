// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.util.OptionalInt;

/**
 * @param requestLimitPerTask   the most model requests one task may make, its sub-agents' included; empty when the number is not limited
 * @param toolCallsLimitPerTask the most tool calls the models of one task may ask for, before any allowance for activity reports; empty
 *                              when not limited
 */
public record BudgetSettings(int tokenBudget, int toolCallsBudget, int executionTimeBudgetSeconds, @NotNull OptionalInt requestLimitPerTask,
                             @NotNull OptionalInt toolCallsLimitPerTask) {
    public static @NotNull BudgetSettings load(@NotNull ConfigSource source) {
        return new BudgetSettings(
                source.loadPropertyAsInteger("agent.token.budget", "AGENT_TOKEN_BUDGET", false).value(),
                source.loadPropertyAsInteger("agent.tool.calls.budget.unattended", "AGENT_TOOL_CALLS_BUDGET_UNATTENDED", false).value(),
                source.loadPropertyAsInteger("agent.execution.time.budget.seconds", "AGENT_EXECUTION_TIME_BUDGET_SECONDS", false).value(),
                ConfigSource.optionalInt(source.loadOptionalPositiveInteger("agent.request.limit.per.task",
                        "AGENT_REQUEST_LIMIT_PER_TASK")),
                ConfigSource.optionalInt(source.loadOptionalPositiveInteger(
                        "agent.tool.calls.limit.per.task", "AGENT_TOOL_CALLS_LIMIT_PER_TASK")));
    }
}
