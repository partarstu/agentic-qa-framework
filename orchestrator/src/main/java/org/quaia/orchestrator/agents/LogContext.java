// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.MDC;

import java.util.Map;

import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_ID;
import static org.quaia.core.logging.StructuredLogFieldsProvider.TASK_ID;

/** Writes log lines with the task and the agent they concern as the structured log fields. */
final class LogContext {
    private LogContext() {
    }

    /** Runs the log statement with the given task and agent fields, restoring the caller's own fields afterwards. */
    static void logInContext(@Nullable String taskId, @Nullable String agentId, @NotNull Runnable logStatement) {
        var previousContext = MDC.getCopyOfContextMap();
        if (taskId != null) {
            MDC.put(TASK_ID, taskId);
        }
        if (agentId != null) {
            MDC.put(AGENT_ID, agentId);
        }
        try {
            logStatement.run();
        } finally {
            MDC.setContextMap(requireNonNullElse(previousContext, Map.of()));
        }
    }
}
