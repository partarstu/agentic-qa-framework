// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.model.node;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

/** One execution of a test case, kept with its step resolutions for the newest {@code run.history.size} runs. */
public record ExecutionRun(@NotNull UUID id, @NotNull String testCaseName, @NotNull Instant startedAt, @Nullable Instant finishedAt,
                           @NotNull ExecutionMode mode, @Nullable Status status) {
    public static final String LABEL = "ExecutionRun";
    public static final String PROP_STARTED_AT = "startedAt";
    public static final String PROP_FINISHED_AT = "finishedAt";
    public static final String PROP_STATUS = "status";

    public enum Status { PASSED, FAILED, ERROR, ABORTED }

    /**
     * Defines the execution modes for the UI test agent.
     */
    public enum ExecutionMode {
        /** The agent runs on its own, while the operator confirms, halts or redirects it through the prompts of the operator panel. */
        SUPERVISED,

        /**
         * Fully autonomous mode with no user interaction.
         * The agent retries on failures and only stops on terminal errors.
         */
        UNATTENDED
    }
}
