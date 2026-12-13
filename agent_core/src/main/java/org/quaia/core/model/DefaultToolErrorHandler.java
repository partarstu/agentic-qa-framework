// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolErrorContext;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;
import org.quaia.core.clients.mcp.AtlassianMcpTools.McpSessionException;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.*;

public class DefaultToolErrorHandler implements ToolExecutionErrorHandler {
    private static final Logger LOG = LoggerFactory.getLogger(DefaultToolErrorHandler.class);
    private static final List<ErrorCategory> terminalErrors = List.of(NON_RETRYABLE_ERROR, TIMEOUT);
    private static final String INVALID_ARGUMENTS_MESSAGE = "The arguments of this tool call could not be parsed: %s. Call the tool " +
            "again with arguments which are valid JSON matching the tool's parameter schema, passing every object parameter as a JSON " +
            "object, not as a string.";
    private final RetryPolicy retryPolicy;
    private final ThreadLocal<InvocationRetryState> retryState =
            ThreadLocal.withInitial(() -> new InvocationRetryState(null, new HashMap<>()));
    private final boolean failOnTimeout;
    private final Map<String, Integer> maxRetriesByToolName;

    // The retry budget belongs to one AI service invocation and to one tool: a budget used up by an earlier step must not fail the
    // next one, and the failures of one tool must not use up the budget of another.
    private record InvocationRetryState(@Nullable UUID invocationId, Map<String, RetryState> statesByToolName) {
    }

    public DefaultToolErrorHandler(RetryPolicy retryPolicy) {
        this(retryPolicy, true);
    }

    public DefaultToolErrorHandler(RetryPolicy retryPolicy, boolean failOnTimeout) {
        this(retryPolicy, failOnTimeout, Map.of());
    }

    /** A handler that gives each tool named in the map its own number of retries instead of the one of the policy. */
    public DefaultToolErrorHandler(RetryPolicy retryPolicy, boolean failOnTimeout, @NotNull Map<String, Integer> maxRetriesByToolName) {
        this.retryPolicy = retryPolicy;
        this.failOnTimeout = failOnTimeout;
        this.maxRetriesByToolName = Map.copyOf(maxRetriesByToolName);
    }

    /**
     * Returns malformed tool-call arguments to the model, which can correct them itself, counting them against the same retries of
     * the tool as its execution errors.
     */
    public @NotNull ToolArgumentsErrorHandler toolArgumentsErrorHandler() {
        return (error, context) -> handleRetryableToolError(context, INVALID_ARGUMENTS_MESSAGE.formatted(error.getMessage()), true);
    }

    public void reset() {
        retryState.remove();
    }

    /**
     * Starts the retry count of a tool afresh after it succeeded, so that only its consecutive failures use up its retries.
     */
    public void resetRetries(@NotNull ToolExecution execution) {
        var current = retryState.get();
        if (Objects.equals(current.invocationId(), invocationIdOf(execution.invocationContext()))) {
            current.statesByToolName().remove(execution.request().name());
        }
    }

    protected List<ErrorCategory> getTerminalErrors() {
        return terminalErrors;
    }

    @Override
    public ToolErrorHandlerResult handle(Throwable error, ToolErrorContext context) {
        if (error instanceof ToolExecutionException toolExecutionException) {
            if (getTerminalErrors().contains(toolExecutionException.getErrorCategory())) {
                throw toolExecutionException;
            } else {
                return handleRetryableToolError(context, toolExecutionException.getMessage());
            }
        } else {
            throw unhandledError(error);
        }
    }

    /**
     * Ends the agent invocation with an error which is not given back to the model, keeping an exhausted budget, the
     * interruption of a sub-agent, a prompt-guard rejection and the cancellation of the task as they are, so that their callers can tell
     * them apart.
     */
    protected static RuntimeException unhandledError(@Nullable Throwable error) {
        return switch (error) {
            case BudgetExceededException budgetExceeded -> budgetExceeded;
            case AgentInterruptedException interruption -> interruption;
            case PromptGuardException rejection -> rejection;
            case CancellationException cancellation -> cancellation;
            case McpSessionException sessionFailure -> sessionFailure;
            case null, default -> new RuntimeException(error);
        };
    }

    protected ToolErrorHandlerResult handleRetryableToolError(ToolErrorContext context, String message) throws ToolExecutionException {
        return handleRetryableToolError(context, message, failOnTimeout);
    }

    protected ToolErrorHandlerResult handleRetryableToolError(ToolErrorContext context, String message, boolean failWhenExhausted)
            throws ToolExecutionException {
        var state = retryStateOf(context);
        state.startIfNotStarted();
        int attempts = state.incrementAttempts();
        long elapsedTime = state.getElapsedTime();
        boolean isTimeout = retryPolicy.timeoutMillis() > 0 && elapsedTime > retryPolicy.timeoutMillis();
        int maxRetries = maxRetriesByToolName.getOrDefault(context.toolExecutionRequest().name(), retryPolicy.maxRetries());
        boolean isMaxRetriesReached = attempts > maxRetries;

        if (isTimeout && failWhenExhausted) {
            throw new ToolExecutionException("Retry policy exceeded because of timeout. Original error: " + message, TIMEOUT);
        } else if (isMaxRetriesReached && failWhenExhausted) {
            throw new ToolExecutionException("Retry policy exceeded because of max retries. Original error: " + message, TIMEOUT);
        } else {
            LOG.info("Passing the following tool execution error to the agent: '{}'", message);
            return new ToolErrorHandlerResult(message);
        }
    }

    private RetryState retryStateOf(ToolErrorContext context) {
        var invocationId = invocationIdOf(context.invocationContext());
        var current = retryState.get();
        if (!Objects.equals(current.invocationId(), invocationId)) {
            current = new InvocationRetryState(invocationId, new HashMap<>());
            retryState.set(current);
        }
        return current.statesByToolName().computeIfAbsent(context.toolExecutionRequest().name(), _ -> new RetryState());
    }

    private static @Nullable UUID invocationIdOf(@Nullable InvocationContext invocationContext) {
        return invocationContext != null ? invocationContext.invocationId() : null;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (obj == null || obj.getClass() != this.getClass()) {
            return false;
        }
        var that = (DefaultToolErrorHandler) obj;
        return Objects.equals(this.retryPolicy, that.retryPolicy) && Objects.equals(this.maxRetriesByToolName, that.maxRetriesByToolName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(retryPolicy, maxRetriesByToolName);
    }

    @Override
    public String toString() {
        return "DefaultToolErrorHandler[retryPolicy=%s, maxRetriesByToolName=%s]".formatted(retryPolicy, maxRetriesByToolName);
    }

    static final class RetryState {
        private final AtomicInteger attempts = new AtomicInteger(0);
        private final AtomicLong startTime = new AtomicLong(0);

        public void reset() {
            attempts.set(0);
            startTime.set(0);
        }

        public int incrementAttempts() {
            return attempts.incrementAndGet();
        }

        public void startIfNotStarted() {
            startTime.compareAndSet(0, System.currentTimeMillis());
        }

        public long getElapsedTime() {
            long start = startTime.get();
            return start == 0 ? 0 : System.currentTimeMillis() - start;
        }

        public int getAttempts() {
            return attempts.get();
        }
    }
}
