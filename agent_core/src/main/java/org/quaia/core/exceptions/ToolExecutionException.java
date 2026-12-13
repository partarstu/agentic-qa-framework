// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.exceptions;

import org.jetbrains.annotations.NotNull;

public class ToolExecutionException extends RuntimeException {
    private final ErrorCategory errorCategory;

    public ToolExecutionException(String message, ErrorCategory errorCategory) {
        super(message);
        this.errorCategory = errorCategory;
    }

    public ToolExecutionException(String message, ErrorCategory errorCategory, @NotNull Throwable cause) {
        super(message, cause);
        this.errorCategory = errorCategory;
    }

    /** A mistake of the model in a tool call, which goes back to the model with the message so that it can correct the call. */
    public static @NotNull ToolExecutionException retryable(@NotNull String message) {
        return new ToolExecutionException(message, ErrorCategory.TRANSIENT_TOOL_ERROR);
    }

    public ErrorCategory getErrorCategory() {
        return errorCategory;
    }

    /**
     * Categories of errors that can occur during agent execution.
     * These categories determine the retry strategy and logging level.
     */
    public enum ErrorCategory {
        /**
         * User explicitly interrupted the execution.
         * Retry: NO
         * Severity: INFO
         */
        TERMINATION_BY_USER,

        /**
         * A transient error occurred with a tool or external service (e.g., network glitch).
         * Retry: YES (Exponential backoff)
         * Severity: WARN
         */
        TRANSIENT_TOOL_ERROR,

        /**
         * A fatal error that cannot be recovered from (e.g., invalid configuration).
         * Retry: NO
         * Severity: ERROR
         */
        NON_RETRYABLE_ERROR,

        /**
         * Execution timed out.
         * Retry: YES (Bounded if budget allows)
         * Severity: WARN
         */
        TIMEOUT,

        /**
         * Unknown error category.
         * Retry: NO
         * Severity: ERROR
         */
        UNKNOWN
    }
}
