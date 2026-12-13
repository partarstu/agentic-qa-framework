// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.agents;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.exception.HttpException;
import com.fasterxml.jackson.databind.type.TypeFactory;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.exception.UnresolvedModelServerException;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.dto.OperationExecutionResult.ExecutionStatus;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.error.RetryPolicy.Outcome.Done;
import org.quaia.core.error.RetryPolicy.Outcome.Retryable;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.mcp.AtlassianMcpTools.McpSessionException;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.model.DefaultToolErrorHandler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.*;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TERMINATION_BY_USER;


import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.isBlank;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;

public interface GenericAiAgent<T extends FinalResult> {
    Logger LOG = LoggerFactory.getLogger(GenericAiAgent.class);
    /** Three runs at most, the second after 5 s and the third after another 10 s. */
    RetryPolicy TRANSIENT_PROVIDER_FAILURE_RETRY_POLICY = new RetryPolicy(2, 5_000, Long.MAX_VALUE, 2);

    default OperationExecutionResult<T> createSuccessResult(T result) {
        return new OperationExecutionResult<>(SUCCESS, "Execution successful", result);
    }

    default OperationExecutionResult<T> createErrorResult(ExecutionStatus status, String message, T result) {
        return new OperationExecutionResult<>(status, message, result);
    }

    String getAgentTaskDescription();

    /**
     * Executes an operation and returns the execution result. A transient failure of the model provider runs the operation again within
     * {@link #transientProviderFailureRetryPolicy()}; any other exception ends the execution without a retry. The concept of each agent
     * is to execute everything using tools, including returning a result. Any exception thrown by {@link DefaultToolErrorHandler} is
     * treated as the one that implies no retries. An {@link AgentInterruptedException}, a {@link PromptGuardException} and a
     * {@link BudgetExceededException}, which the task's model raises before a request its budget no longer allows, are not turned
     * into a result but propagate to the caller, because each of them ends the whole task. The cancellation of the
     * task, a {@link CancellationException} or any exception on an interrupted thread, propagates as a {@link CancellationException}
     * without an error being logged.
     *
     * @param operation - operation to execute
     * @return - execution result containing the optional operation result
     */
    @NotNull
    default OperationExecutionResult<T> executeAndGetResult(Supplier<Result<?>> operation) {
        try {
            Result<?> resultWrapper = retryingTransientProviderFailures(operation);
            T result = extractResult(resultWrapper);
            return createSuccessResult(result);
        } catch (AgentInterruptedException | PromptGuardException | BudgetExceededException | CancellationException e) {
            throw e;
        } catch (Throwable e) {
            String taskDescription = getAgentTaskDescription();
            if (e instanceof Exception) {
                rethrowIfCancelled("The model run for %s".formatted(taskDescription), e);
            }
            switch (e) {
                case ToolExecutionException tee when tee.getErrorCategory() == TERMINATION_BY_USER -> {
                    LOG.error("User decided to interrupt execution while agent was {}", taskDescription);
                    return createErrorResult(INTERRUPTED_BY_USER, e.getMessage(), null);
                }
                case ToolExecutionException _ -> {
                    String message = "Got tool error while %s : %s".formatted(taskDescription, e.getMessage());
                    LOG.error(message, e);
                    return createErrorResult(ERROR, errorMessageOf(e), null);
                }
                default -> {
                    String message = "Error while %s".formatted(taskDescription);
                    LOG.error(message, e);
                    return createErrorResult(ERROR, errorMessageOf(e), null);
                }
            }
        }
    }


    /** How often and how long apart an operation that failed on a transient provider error is run again. */
    default RetryPolicy transientProviderFailureRetryPolicy() {
        return TRANSIENT_PROVIDER_FAILURE_RETRY_POLICY;
    }

    private Result<?> retryingTransientProviderFailures(Supplier<Result<?>> operation) {
        try {
            return transientProviderFailureRetryPolicy().run(LOG, () -> {
                try {
                    return new Done<>(operation.get());
                } catch (RuntimeException e) {
                    if (Thread.currentThread().isInterrupted() || !ProviderFailures.isTransient(e)) {
                        throw e;
                    }
                    var reason = "LLM provider request failed while %s: %s".formatted(getAgentTaskDescription(), errorMessageOf(e));
                    return new Retryable<>(reason, () -> {
                        throw e;
                    });
                }
            });
        } catch (InterruptedException e) {
            throw cancelledRetries(e);
        }
    }

    /**
     * Executes the action as {@link #executeAndGetResult(Supplier)} does and executes it again while its successful result asks for
     * a retry and the policy allows one; a failed execution is not repeated, since its tool errors were already retried.
     *
     * @return the first result that needs no retry, an error, or the last result when the policy allows no further retry
     */
    @NotNull
    default OperationExecutionResult<T> executeWithRetry(Supplier<Result<?>> action, @NotNull Predicate<T> shouldRetry, RetryPolicy policy) {
        String taskDescription = getAgentTaskDescription();
        try {
            return policy.run(LOG, () -> {
                var operationResult = executeAndGetResult(action);
                if (!operationResult.isSuccess()) {
                    LOG.warn("Got error while {}, no retries will be made.", taskDescription);
                    return new Done<>(operationResult);
                }
                var result = operationResult.getResultPayload();
                if (!shouldRetry.test(result)) {
                    return new Done<>(operationResult);
                }
                return new Retryable<>("%s has the following result: '%s'".formatted(taskDescription, result), () -> {
                    LOG.warn("{} needs no further retry by its policy. Last result: {}", taskDescription, result);
                    return operationResult;
                });
            });
        } catch (InterruptedException e) {
            throw cancelledRetries(e);
        }
    }

    private CancellationException cancelledRetries(InterruptedException interruption) {
        Thread.currentThread().interrupt();
        return cancellationOf("The model run for %s was cancelled.".formatted(getAgentTaskDescription()), interruption);
    }

    @SuppressWarnings("unchecked")
    @Nullable
    default T extractResult(Result<?> resultWrapper) {
        if (resultWrapper == null) {
            return null;
        }
        if (resultWrapper.content() != null) {
            try {
                return (T) resultWrapper.content();
            } catch (ClassCastException e) {
                LOG.warn("Result content is of unexpected type: {}", resultWrapper.content());
            }
        }

        if (resultWrapper.toolExecutions() != null && !resultWrapper.toolExecutions().isEmpty()) {
            Object executionResult = resultWrapper.toolExecutions().getLast().resultObject();
            if (executionResult instanceof ExecutionInterruption(var reason)) {
                var returnedResult = resultBeforeTrailingInterruptions(resultWrapper.toolExecutions(), resultType())
                        .orElseThrow(() -> new AgentInterruptedException(reason));
                LOG.warn("The agent interrupted its run after it returned its result, which counts, while {}: {}",
                        getAgentTaskDescription(), reason);
                executionResult = returnedResult;
            }
            try {
                return (T) executionResult;
            } catch (ClassCastException e) {
                LOG.warn("Could not cast tool execution result '{}' to the expected type.", executionResult);
            }
        }
        return null;
    }

    // A model may answer with its result tool and then the interruption tool in one response; the result tool already checked the result.
    // Another tool may return a FinalResult of another type, which is no result of this agent.
    private static Optional<FinalResult> resultBeforeTrailingInterruptions(List<ToolExecution> executions,
                                                                           Class<?> resultType) {
        for (int index = executions.size() - 1; index >= 0; index--) {
            var resultObject = executions.get(index).resultObject();
            if (!(resultObject instanceof ExecutionInterruption)) {
                return resultObject instanceof FinalResult result && resultType.isInstance(result) ? Optional.of(result) : Optional.empty();
            }
        }
        return Optional.empty();
    }

    // The type argument of GenericAiAgent as this agent's class or proxy binds it; FinalResult when it is not bound.
    private Class<?> resultType() {
        var typeParameters = TypeFactory.defaultInstance().constructType(getClass()).findTypeParameters(GenericAiAgent.class);
        return typeParameters.length == 1 ? typeParameters[0].getRawClass() : FinalResult.class;
    }

    /**
     * The decision of an agent to end its run without a result, offered to every agent as a tool.
     */
    @Description("Represents the information about the interruption of an execution")
    record ExecutionInterruption(
            @Description(REASON_FIELD_DESCRIPTION) String reason) {
        private static final String TOOL_DESCRIPTION = "Interrupts the execution immediately without producing any result.";
        public static final String REASON_FIELD_DESCRIPTION = "The reason why the execution has been interrupted.";

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static ExecutionInterruption interruptExecution(@P(REASON_FIELD_DESCRIPTION) String reason) {
            if (isBlank(reason)) {
                throw retryable("The reason of the interruption must not be blank.");
            }
            return new ExecutionInterruption(reason);
        }
    }

    /**
     * Thrown when an agent ends its run through the interruption tool because it cannot produce its result.
     */
    final class AgentInterruptedException extends RuntimeException {
        private final String reason;

        public AgentInterruptedException(@NotNull String reason) {
            super("The agent interrupted its execution: %s".formatted(reason));
            this.reason = reason;
        }

        public @NotNull String getReason() {
            return reason;
        }
    }

    /**
     * Tells a transient failure of the model provider, which a new run may not meet again, from every other failure of an agent run.
     */
    final class ProviderFailures {
        private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(404, 429, 500, 502, 503, 504);

        private ProviderFailures() {
        }

        /**
         * Whether the failure is a transport error or a provider response with a retryable status; a failure that carries others as
         * suppressed exceptions, e.g. of runs that failed together, is transient only when every one of them is.
         */
        public static boolean isTransient(@NotNull Throwable failure) {
            return isTransientCause(failure) && Arrays.stream(failure.getSuppressed()).allMatch(ProviderFailures::isTransient);
        }

        /**
         * A provider's status decides wherever it is in the cause chain, so a 408 that the client maps to a timeout is no transport error.
         */
        private static boolean isTransientCause(Throwable failure) {
            var causes = causeChainOf(failure);
            if (causes.stream().anyMatch(cause -> cause instanceof PromptGuardException || cause instanceof BudgetExceededException
                    || cause instanceof AgentInterruptedException || cause instanceof ToolExecutionException
                    || cause instanceof McpSessionException)) {
                return false;
            }
            var status = causes.stream().<Integer>mapMulti((cause, statuses) -> {
                if (cause instanceof HttpException http) {
                    statuses.accept(http.statusCode());
                }
            }).findFirst();
            if (status.isPresent()) {
                return RETRYABLE_STATUS_CODES.contains(status.get());
            }
            return causes.stream().anyMatch(cause -> cause instanceof TimeoutException || cause instanceof UnresolvedModelServerException
                    || cause instanceof IOException);
        }

        private static List<Throwable> causeChainOf(Throwable failure) {
            var causes = new ArrayList<Throwable>();
            for (Throwable cause = failure; cause != null && !causes.contains(cause); cause = cause.getCause()) {
                causes.add(cause);
            }
            return causes;
        }
    }
}
