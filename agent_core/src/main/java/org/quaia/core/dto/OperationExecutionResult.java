// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import dev.langchain4j.model.output.structured.Description;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;

@Description("Result of executing a single operation")
public class OperationExecutionResult<T> {
    @Description("Execution status indicating success, error, or user interruption")
    protected final ExecutionStatus executionStatus;
    @Description("Human-readable message describing the execution result")
    protected final String message;
    @Description("Strongly-typed payload containing the specific result data (nullable)")
    protected final @Nullable T resultPayload;

    public OperationExecutionResult(ExecutionStatus executionStatus, String message, @Nullable T resultPayload) {
        this.executionStatus = executionStatus;
        this.message = message;
        this.resultPayload = resultPayload;
    }

    public OperationExecutionResult(ExecutionStatus executionStatus, String message) {
        this(executionStatus, message, null);
    }

    /**
     * Returns true if the execution was successful.
     */
    public boolean isSuccess() {
        return executionStatus == SUCCESS;
    }

    public ExecutionStatus getExecutionStatus() {
        return executionStatus;
    }

    public String getMessage() {
        return message;
    }

    public @Nullable T getResultPayload() {
        return resultPayload;
    }

    /**
     * The payload of a successful execution.
     *
     * @throws IllegalStateException with the execution's message when it failed, or with {@code noResultMessage} when it succeeded
     *                               without a payload
     */
    public @NotNull T resultOrThrow(@NotNull String noResultMessage) {
        if (!isSuccess()) {
            throw new IllegalStateException(message);
        }
        if (resultPayload == null) {
            throw new IllegalStateException(noResultMessage);
        }
        return resultPayload;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (obj == null || obj.getClass() != this.getClass()) {
            return false;
        }
        var that = (OperationExecutionResult<?>) obj;
        return Objects.equals(this.executionStatus, that.executionStatus) &&
                Objects.equals(this.message, that.message) &&
                Objects.equals(this.resultPayload, that.resultPayload);
    }

    @Override
    public int hashCode() {
        return Objects.hash(executionStatus, message, resultPayload);
    }

    @Override
    public String toString() {
        return "OperationExecutionResult[" +
                "executionStatus=" + executionStatus + ", " +
                "message=" + message + ", " +
                "resultPayload=" + resultPayload + ", ";
    }

    public enum ExecutionStatus {
        SUCCESS, ERROR, INTERRUPTED_BY_USER
    }
}
