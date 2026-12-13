// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolErrorContext;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecution;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;
import org.quaia.core.clients.mcp.AtlassianMcpTools.McpSessionException;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.model.DefaultToolErrorHandler.RetryState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.ConnectException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;

class DefaultToolErrorHandlerTest {
    private static final String TOOL_NAME = "searchElement";

    private DefaultToolErrorHandler handler;
    private RetryPolicy retryPolicy;

    @BeforeEach
    void setUp() {
        retryPolicy = new RetryPolicy(3, 100, 1000);
        handler = new DefaultToolErrorHandler(retryPolicy);
    }

    @Test
    void handle_shouldThrowTerminalError() {
        ToolExecutionException terminalError = new ToolExecutionException("Terminal", ErrorCategory.NON_RETRYABLE_ERROR);
        ToolErrorContext context = toolContext(TOOL_NAME);

        assertThatThrownBy(() -> handler.handle(terminalError, context))
                .isSameAs(terminalError);
    }

    @Test
    void handle_shouldReturnRetryableErrorResult() {
        ToolExecutionException retryableError = new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR);
        ToolErrorContext context = toolContext(TOOL_NAME);

        ToolErrorHandlerResult result = handler.handle(retryableError, context);

        assertThat(result.text()).isEqualTo("Retryable");
    }

    @Test
    void handle_shouldRethrowTheBudgetError_whenABudgetIsExhausted() {
        var budgetError = new BudgetExceededException("Execution time budget exceeded: 44s > 5s");

        assertThatThrownBy(() -> handler.handle(budgetError, toolContext(TOOL_NAME))).isSameAs(budgetError);
    }

    @Test
    void handle_shouldWrapGenericException() {
        RuntimeException genericError = new RuntimeException("Generic");
        ToolErrorContext context = toolContext(TOOL_NAME);

        assertThatThrownBy(() -> handler.handle(genericError, context))
                .isInstanceOf(RuntimeException.class)
                .hasCause(genericError);
    }

    @Test
    void handle_shouldThrowOnMaxRetriesReached() {
        ToolExecutionException retryableError = new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR);
        ToolErrorContext context = toolContext(TOOL_NAME);

        // Perform 3 retries (max is 3, so 4th call should throw)
        handler.handle(retryableError, context);
        handler.handle(retryableError, context);
        handler.handle(retryableError, context);

        assertThatThrownBy(() -> handler.handle(retryableError, context))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Retry policy exceeded because of max retries")
                .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                .isEqualTo(ErrorCategory.TIMEOUT);
    }

    @Test
    void handle_shouldThrowOnTimeout() throws InterruptedException {
        // Small timeout for testing
        RetryPolicy shortTimeoutPolicy = new RetryPolicy(10, 10, 50);
        handler = new DefaultToolErrorHandler(shortTimeoutPolicy);

        ToolExecutionException retryableError = new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR);
        ToolErrorContext context = toolContext(TOOL_NAME);

        handler.handle(retryableError, context);
        Thread.sleep(100); // Wait for timeout

        assertThatThrownBy(() -> handler.handle(retryableError, context))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Retry policy exceeded because of timeout")
                .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                .isEqualTo(ErrorCategory.TIMEOUT);
    }

    @Test
    void handle_shouldStartAFreshRetryBudget_whenTheInvocationChanges() {
        handler = new DefaultToolErrorHandler(new RetryPolicy(1, 100, 1000));
        ToolExecutionException retryableError = new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR);
        ToolErrorContext firstInvocation = contextOfInvocation(UUID.randomUUID());
        ToolErrorContext secondInvocation = contextOfInvocation(UUID.randomUUID());

        handler.handle(retryableError, firstInvocation);
        assertThatThrownBy(() -> handler.handle(retryableError, firstInvocation))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Retry policy exceeded because of max retries");

        ToolErrorHandlerResult result = handler.handle(retryableError, secondInvocation);

        assertThat(result.text()).isEqualTo("Retryable");
    }

    @Test
    void handle_shouldGiveAToolItsOwnNumberOfRetries_whenTheHandlerNamesIt() {
        handler = new DefaultToolErrorHandler(new RetryPolicy(3, 100, 1000), true, Map.of("jira_get_issue", 1));
        var retryableError = new ToolExecutionException("Jira is down", ErrorCategory.TRANSIENT_TOOL_ERROR);
        UUID invocationId = UUID.randomUUID();
        ToolErrorContext jiraCall = contextOfInvocation(invocationId, "jira_get_issue");
        ToolErrorContext searchCall = contextOfInvocation(invocationId, TOOL_NAME);

        assertThat(handler.handle(retryableError, jiraCall).text()).isEqualTo("Jira is down");
        assertThatThrownBy(() -> handler.handle(retryableError, jiraCall))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Retry policy exceeded because of max retries");

        handler.handle(retryableError, searchCall);
        handler.handle(retryableError, searchCall);
        assertThat(handler.handle(retryableError, searchCall).text()).isEqualTo("Jira is down");
    }

    @Test
    void handle_shouldRethrowTheSessionFailure_whenNoMcpSessionCouldBeOpened() {
        var sessionFailure = new McpSessionException("MCP connection failed", new ConnectException("Connection refused"));

        assertThatThrownBy(() -> handler.handle(sessionFailure, toolContext(TOOL_NAME))).isSameAs(sessionFailure);
    }

    @Test
    void handle_shouldCountTheRetriesOfEveryToolSeparately() {
        handler = new DefaultToolErrorHandler(new RetryPolicy(1, 100, 1000));
        ToolExecutionException retryableError = new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR);
        UUID invocationId = UUID.randomUUID();
        ToolErrorContext searchCall = contextOfInvocation(invocationId, TOOL_NAME);
        ToolErrorContext resultCall = contextOfInvocation(invocationId, "endExecutionAndGetFinalResult");

        handler.handle(retryableError, searchCall);
        assertThatThrownBy(() -> handler.handle(retryableError, searchCall))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Retry policy exceeded because of max retries");

        ToolErrorHandlerResult result = handler.handle(retryableError, resultCall);

        assertThat(result.text()).isEqualTo("Retryable");
    }

    @Test
    void resetRetries_shouldStartTheRetriesOfTheToolAfresh_whenTheToolSucceededInTheSameInvocation() {
        handler = new DefaultToolErrorHandler(new RetryPolicy(1, 100, 1000));
        ToolExecutionException retryableError = new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR);
        InvocationContext invocationContext = mock(InvocationContext.class);
        when(invocationContext.invocationId()).thenReturn(UUID.randomUUID());
        ToolErrorContext context = toolContext(TOOL_NAME);
        when(context.invocationContext()).thenReturn(invocationContext);
        handler.handle(retryableError, context);

        handler.resetRetries(ToolExecution.builder()
                .request(ToolExecutionRequest.builder().id("call-2").name(TOOL_NAME).arguments("{}").build())
                .result("found")
                .invocationContext(invocationContext)
                .build());

        assertThat(handler.handle(retryableError, context).text()).isEqualTo("Retryable");
    }

    @Test
    void toolArgumentsErrorHandler_shouldShareTheRetriesOfTheToolWithItsExecutionErrors() {
        handler = new DefaultToolErrorHandler(new RetryPolicy(1, 100, 1000));
        ToolErrorContext context = contextOfInvocation(UUID.randomUUID());
        handler.toolArgumentsErrorHandler().handle(new IllegalArgumentException("Unexpected end-of-input"), context);

        assertThatThrownBy(() -> handler.handle(new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR), context))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Retry policy exceeded because of max retries");
    }

    @Test
    void handle_shouldRethrowTheInterruptionOfASubAgentAsItIs() {
        var interruption = new AgentInterruptedException("the requirement is not available");

        assertThatThrownBy(() -> handler.handle(interruption, toolContext(TOOL_NAME))).isSameAs(interruption);
    }

    @Test
    void handle_shouldRethrowAPromptGuardRejectionOfASubAgentAsItIs_insteadOfPassingItToTheModel() {
        var rejection = new PromptGuardException("Prompt injection attack detected in the tool result of 'read_page'.");

        assertThatThrownBy(() -> handler.handle(rejection, toolContext(TOOL_NAME))).isSameAs(rejection);
    }

    @Test
    void handle_shouldRethrowTheCancellationOfTheTaskAsItIs_insteadOfPassingItToTheModel() {
        var cancellation = new CancellationException("Cancelled while summarizing the release notes");

        assertThatThrownBy(() -> handler.handle(cancellation, toolContext(TOOL_NAME))).isSameAs(cancellation);
    }

    private static ToolErrorContext contextOfInvocation(UUID invocationId) {
        return contextOfInvocation(invocationId, TOOL_NAME);
    }

    private static ToolErrorContext contextOfInvocation(UUID invocationId, String toolName) {
        InvocationContext invocationContext = mock(InvocationContext.class);
        when(invocationContext.invocationId()).thenReturn(invocationId);
        ToolErrorContext context = toolContext(toolName);
        when(context.invocationContext()).thenReturn(invocationContext);
        return context;
    }

    private static ToolErrorContext toolContext(String toolName) {
        ToolErrorContext context = mock(ToolErrorContext.class);
        when(context.toolExecutionRequest()).thenReturn(ToolExecutionRequest.builder().id("call-1").name(toolName).arguments("{}").build());
        return context;
    }

    @Test
    void toolArgumentsErrorHandler_shouldReturnTheParseErrorToTheModel() {
        ToolArgumentsErrorHandler argumentsHandler = new DefaultToolErrorHandler(retryPolicy).toolArgumentsErrorHandler();

        ToolErrorHandlerResult result = argumentsHandler.handle(new IllegalArgumentException("Unexpected end-of-input"),
                toolContext(TOOL_NAME));

        assertThat(result.text()).isEqualTo("The arguments of this tool call could not be parsed: Unexpected end-of-input. Call " +
                "the tool again with arguments which are valid JSON matching the tool's parameter schema, passing every object " +
                "parameter as a JSON object, not as a string.");
    }

    @Test
    void toolArgumentsErrorHandler_shouldThrowOnMaxRetriesReached() {
        ToolArgumentsErrorHandler argumentsHandler = new DefaultToolErrorHandler(new RetryPolicy(1, 100, 1000)).toolArgumentsErrorHandler();
        IllegalArgumentException parseError = new IllegalArgumentException("Unexpected end-of-input");
        ToolErrorContext context = toolContext(TOOL_NAME);

        argumentsHandler.handle(parseError, context);

        assertThatThrownBy(() -> argumentsHandler.handle(parseError, context))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Retry policy exceeded because of max retries")
                .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                .isEqualTo(ErrorCategory.TIMEOUT);
    }

    @Test
    void reset_shouldClearRetryState() {
        ToolExecutionException retryableError = new ToolExecutionException("Retryable", ErrorCategory.TRANSIENT_TOOL_ERROR);
        ToolErrorContext context = toolContext(TOOL_NAME);

        handler.handle(retryableError, context);
        handler.reset();
        
        // After reset, attempts should start from 1 again
        ToolErrorHandlerResult result = handler.handle(retryableError, context);
        assertThat(result.text()).isEqualTo("Retryable");
    }

    @Test
    void equalsAndHashCode_shouldWork() {
        DefaultToolErrorHandler handler2 = new DefaultToolErrorHandler(retryPolicy);
        DefaultToolErrorHandler handler3 = new DefaultToolErrorHandler(new RetryPolicy(1, 1, 1));

        assertThat(handler).isEqualTo(handler2);
        assertThat(handler).hasSameHashCodeAs(handler2);
        assertThat(handler).isNotEqualTo(handler3);
        assertThat(handler).isNotEqualTo(null);
        assertThat(handler).isNotEqualTo("string");
    }

    @Test
    void toString_shouldWork() {
        assertThat(handler.toString()).contains("DefaultToolErrorHandler");
        assertThat(handler.toString()).contains("retryPolicy");
    }

    @Nested
    class RetryStateTests {
        @Test
        void shouldTrackAttempts() {
            RetryState state = new RetryState();
            assertThat(state.getAttempts()).isEqualTo(0);

            assertThat(state.incrementAttempts()).isEqualTo(1);
            assertThat(state.getAttempts()).isEqualTo(1);

            assertThat(state.incrementAttempts()).isEqualTo(2);
            assertThat(state.getAttempts()).isEqualTo(2);
        }

        @Test
        void shouldTrackElapsedTime() throws InterruptedException {
            RetryState state = new RetryState();
            assertThat(state.getElapsedTime()).isEqualTo(0);

            state.startIfNotStarted();
            Thread.sleep(50);

            long elapsed = state.getElapsedTime();
            assertThat(elapsed).isGreaterThanOrEqualTo(50);

            // startIfNotStarted should not reset the time if already started
            state.startIfNotStarted();
            Thread.sleep(50);

            long elapsed2 = state.getElapsedTime();
            assertThat(elapsed2).isGreaterThanOrEqualTo(100);
        }

        @Test
        void reset_shouldClearState() {
            RetryState state = new RetryState();
            state.startIfNotStarted();
            state.incrementAttempts();

            state.reset();

            assertThat(state.getAttempts()).isEqualTo(0);
            assertThat(state.getElapsedTime()).isEqualTo(0);
        }
    }
}
