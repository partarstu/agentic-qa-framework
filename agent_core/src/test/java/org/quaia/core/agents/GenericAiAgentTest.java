// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.agents;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.agents.AgentServiceDefaultsTest.CountingTools;
import org.quaia.core.agents.AgentServiceDefaultsTest.TestResult;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.agents.GenericAiAgent.ExecutionInterruption;
import org.quaia.core.agents.GenericAiAgent.ProviderFailures;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.clients.mcp.AtlassianMcpTools.McpSessionException;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.tools.InheritanceAwareToolProvider;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.agents.AgentServiceDefaults.withAgentDefaults;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;

class GenericAiAgentTest {
    private static final RetryPolicy RETRY_POLICY = new RetryPolicy(2, 0, 0);
    private static final String INTERRUPTION_ARGUMENTS = "{\"reason\": \"the login page is not reachable\"}";

    private final TestAgent agent = new TestAgent();

    @AfterEach
    void resetBudget() {
    }

    @Test
    void extractResult_shouldThrowTheReasonOfTheInterruption_whenTheRunEndsWithTheInterruptionTool() {
        var result = resultEndingWith(new ExecutionInterruption("the login page is not reachable"));

        assertThatThrownBy(() -> agent.extractResult(result))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessage("The agent interrupted its execution: the login page is not reachable")
                .satisfies(e -> assertThat(((AgentInterruptedException) e).getReason()).isEqualTo("the login page is not reachable"));
    }

    @Test
    void extractResult_shouldReturnTheResult_whenTheRunEndsWithTheResultTool() {
        assertThat(agent.extractResult(resultEndingWith(new TestResult("done")))).isEqualTo(new TestResult("done"));
    }

    @Test
    void executeAndGetResult_shouldLetTheInterruptionPass_insteadOfReturningAnErrorResult() {
        var result = resultEndingWith(new ExecutionInterruption("no data"));

        assertThatThrownBy(() -> agent.executeAndGetResult(() -> result))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("no data");
    }

    @Test
    void executeWithRetry_shouldNotRetry_whenTheAgentInterruptsItsRun() {
        var attempts = new AtomicInteger();

        assertThatThrownBy(() -> agent.executeWithRetry(() -> {
            attempts.incrementAndGet();
            return resultEndingWith(new ExecutionInterruption("no data"));
        }, _ -> true, new RetryPolicy(3, 0, 1000)))
                .isInstanceOf(AgentInterruptedException.class);
        assertThat(attempts).hasValue(1);
    }

    @Test
    void executeWithRetry_shouldEndAsCancelledKeepingTheInterrupt_whenTheWaitBeforeARetryIsInterrupted() {
        var attempts = new AtomicInteger();
        try {
            assertThatThrownBy(() -> agent.executeWithRetry(() -> {
                attempts.incrementAndGet();
                Thread.currentThread().interrupt();
                return Result.<TestResult>builder().content(new TestResult("again")).build();
            }, _ -> true, new RetryPolicy(3, 1_000, 0)))
                    .isInstanceOf(CancellationException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(attempts).hasValue(1);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void executeAndGetResult_shouldLetAPromptGuardRejectionPass_insteadOfReturningAnErrorResult() {
        var rejection = new PromptGuardException("Prompt injection attack detected in the user prompt.");

        assertThatThrownBy(() -> agent.executeAndGetResult(() -> {
            throw rejection;
        })).isSameAs(rejection);
    }

    @Test
    void executeAndGetResult_shouldLetACancellationPass_withoutLoggingAnError() {
        var cancellation = new CancellationException("The rebuild of test case 'Login' was cancelled");

        var logged = loggedMessagesOf(GenericAiAgent.class, () -> assertThatThrownBy(() -> agent.executeAndGetResult(() -> {
            throw cancellation;
        })).isSameAs(cancellation));

        assertThat(logged).isEmpty();
    }

    @Test
    void executeAndGetResult_shouldThrowTheCancellationWithoutRetryingOrLoggingAnError_whenTheOperationFailsOnAnInterruptedThread() {
        var attempts = new AtomicInteger();
        var failure = new RuntimeException(new ConnectException("connection reset"));

        var logged = loggedMessagesOf(GenericAiAgent.class, () -> {
            try {
                assertThatThrownBy(() -> agent.executeAndGetResult(() -> {
                    attempts.incrementAndGet();
                    Thread.currentThread().interrupt();
                    throw failure;
                })).isInstanceOf(CancellationException.class)
                        .hasMessage("The model run for testing the result extraction was cancelled.")
                        .hasCause(failure);
            } finally {
                Thread.interrupted();
            }
        });

        assertThat(attempts).hasValue(1);
        assertThat(logged).isEmpty();
    }

    @Test
    void executeAndGetResult_shouldReturnAnErrorResultAndLogIt_whenAnErrorIsThrownOnAnInterruptedThread() {
        var error = new StackOverflowError("recursion in a tool");
        var result = new AtomicReference<OperationExecutionResult<TestResult>>();

        var logged = loggedMessagesOf(GenericAiAgent.class, () -> {
            try {
                result.set(agent.executeAndGetResult(() -> {
                    Thread.currentThread().interrupt();
                    throw error;
                }));
            } finally {
                Thread.interrupted();
            }
        });

        assertThat(result.get().getExecutionStatus()).isEqualTo(ERROR);
        assertThat(logged).contains("Error while testing the result extraction");
    }

    @Test
    void executeWithRetry_shouldNotRetry_whenThePromptGuardRejectsTheInput() {
        var attempts = new AtomicInteger();

        assertThatThrownBy(() -> agent.executeWithRetry(() -> {
            attempts.incrementAndGet();
            throw new PromptGuardException("Failed to check prompt injection: connection refused");
        }, _ -> true, new RetryPolicy(3, 0, 1000)))
                .isInstanceOf(PromptGuardException.class);
        assertThat(attempts).hasValue(1);
    }

    @Test
    void executeAndGetResult_shouldRunTheCallsAfterTheInterruptionAndGoOn_whenTheInterruptionIsNotTheLastCallOfAResponse() {
        var tools = new CountingTools();
        var model = FakeChatModel.answering(
                response(call("interruptExecution", INTERRUPTION_ARGUMENTS), call("countCall", "{}")),
                response(call("endExecutionAndGetFinalResult", "{\"result\": {\"value\": \"done\"}}")));
        var serviceAgent = serviceAgent(model, tools);

        var result = serviceAgent.executeAndGetResult(() -> serviceAgent.run("go"));

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(tools.calls).isEqualTo(1);
    }

    @Test
    void executeAndGetResult_shouldEndWithTheInterruptionAfterRunningTheCallsBeforeIt_whenTheInterruptionIsTheLastCallOfAResponse() {
        var tools = new CountingTools();
        var model = FakeChatModel.answering(response(call("countCall", "{}"), call("interruptExecution", INTERRUPTION_ARGUMENTS)));
        var serviceAgent = serviceAgent(model, tools);

        assertThatThrownBy(() -> serviceAgent.executeAndGetResult(() -> serviceAgent.run("go")))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("the login page is not reachable");
        assertThat(tools.calls).isEqualTo(1);
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void executeAndGetResult_shouldReturnTheResult_whenTheResponseInterruptsTheRunAfterReturningIt() {
        var model = FakeChatModel.answering(response(call("endExecutionAndGetFinalResult", "{\"result\": {\"value\": \"done\"}}"),
                call("interruptExecution", INTERRUPTION_ARGUMENTS)));
        var serviceAgent = serviceAgent(model, new CountingTools());

        var result = serviceAgent.executeAndGetResult(() -> serviceAgent.run("go"));

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void extractResult_shouldReturnTheResultBeforeTheInterruptions_whenTheRunEndsWithSeveralOfThem() {
        var result = resultOf(new TestResult("done"), new ExecutionInterruption("first"), new ExecutionInterruption("second"));

        assertThat(agent.extractResult(result)).isEqualTo(new TestResult("done"));
    }

    @Test
    void extractResult_shouldThrowTheInterruption_whenAnotherToolsAnswerStandsBetweenTheResultAndTheInterruption() {
        var result = resultOf(new TestResult("done"), "counted", new ExecutionInterruption("the login page is not reachable"));

        assertThatThrownBy(() -> agent.extractResult(result)).isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("the login page is not reachable");
    }

    @Test
    void extractResult_shouldThrowTheInterruption_whenTheResultBeforeItIsAnotherToolsResultOfAnotherType() {
        var result = resultOf(new OtherResult("two duplicates"), new ExecutionInterruption("the bug tracker is not reachable"));

        assertThatThrownBy(() -> agent.extractResult(result)).isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("the bug tracker is not reachable");
    }

    @Test
    void extractResult_shouldReturnTheResultBeforeTheInterruption_whenTheAgentGetsItsResultTypeThroughAGenericInterface() {
        var result = resultOf(new TestResult("done"), new ExecutionInterruption("first"));

        assertThat(new InheritingAgent().extractResult(result)).isEqualTo(new TestResult("done"));
    }

    @Test
    void executeAndGetResult_shouldReturnABlankReasonToTheModel_insteadOfInterrupting() {
        var model = FakeChatModel.answering(
                response(call("interruptExecution", "{\"reason\": \" \"}")),
                response(call("endExecutionAndGetFinalResult", "{\"result\": {\"value\": \"done\"}}")));
        var serviceAgent = serviceAgent(model, new CountingTools());

        var result = serviceAgent.executeAndGetResult(() -> serviceAgent.run("go"));

        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
    }

    private static Result<String> resultEndingWith(Object resultObject) {
        return resultOf(resultObject);
    }

    private static Result<String> resultOf(Object... resultObjects) {
        var executions = Stream.of(resultObjects)
                .map(resultObject -> ToolExecution.builder()
                        .request(call("anyTool", "{}"))
                        .result(ToolExecutionResult.builder().result(resultObject).resultText(resultObject.toString()).build())
                        .invocationContext(InvocationContext.builder().build())
                        .build())
                .toList();
        return Result.<String>builder().toolExecutions(executions).build();
    }

    private static AgentServiceDefaultsTest.TestAgent serviceAgent(ChatModel model, Object tools) {
        return withAgentDefaults(AiServices.builder(AgentServiceDefaultsTest.TestAgent.class),
                AgentServiceDefaultsTest.testAgentDescription(), new DefaultToolErrorHandler(RETRY_POLICY))
                .chatModel(model)
                .toolProvider(new InheritanceAwareToolProvider<>(new BudgetManager(new AgentConfig()), List.of(tools), TestResult.class))
                .build();
    }

    private static AiMessage response(ToolExecutionRequest... calls) {
        return AiMessage.from(List.of(calls));
    }

    private static ToolExecutionRequest call(String toolName, String arguments) {
        return ToolExecutionRequest.builder().id(toolName + "-call").name(toolName).arguments(arguments).build();
    }

    @Test
    void executeAndGetResult_shouldRunTheOperationAgain_whenTheProviderFailsTransiently() {
        var attempts = new AtomicInteger();

        var result = agent.executeAndGetResult(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new InternalServerException(new HttpException(503, "overloaded"));
            }
            return resultEndingWith(new TestResult("done"));
        });

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.getResultPayload()).isEqualTo(new TestResult("done"));
        assertThat(attempts).hasValue(3);
    }

    @Test
    void executeAndGetResult_shouldReturnAnErrorAfterThreeRuns_whenTheProviderKeepsFailingTransiently() {
        var attempts = new AtomicInteger();

        var logged = loggedMessagesOf(GenericAiAgent.class, () -> {
            var result = agent.executeAndGetResult(() -> {
                attempts.incrementAndGet();
                throw new RuntimeException(new ConnectException("connection refused"));
            });
            assertThat(result.getExecutionStatus()).isEqualTo(ERROR);
        });

        assertThat(attempts).hasValue(3);
        assertThat(logged).anyMatch(line -> line.contains("(attempt 1/3), retrying in 0 ms"))
                .anyMatch(line -> line.contains("(attempt 2/3), retrying in 0 ms"));
    }

    @Test
    void executeAndGetResult_shouldNotRunTheOperationAgain_whenTheProviderRejectsTheRequest() {
        var attempts = new AtomicInteger();

        var result = agent.executeAndGetResult(() -> {
            attempts.incrementAndGet();
            throw new InvalidRequestException(new HttpException(400, "bad request"));
        });

        assertThat(result.getExecutionStatus()).isEqualTo(ERROR);
        assertThat(attempts).hasValue(1);
    }

    @Test
    void transientProviderFailureRetryPolicy_shouldAllowThreeRunsFiveAndTenSecondsApart() {
        var policy = new GenericAiAgent<TestResult>() {
            @Override
            public String getAgentTaskDescription() {
                return "checking the default policy";
            }
        }.transientProviderFailureRetryPolicy();

        assertThat(policy.maxRetries()).isEqualTo(2);
        assertThat(policy.delayBeforeRetry(0)).isEqualTo(5_000);
        assertThat(policy.delayBeforeRetry(1)).isEqualTo(10_000);
    }

    static class TestAgent implements GenericAiAgent<TestResult> {
        private static final RetryPolicy IMMEDIATE_RETRIES = new RetryPolicy(2, 0, Long.MAX_VALUE, 2);

        @Override
        public String getAgentTaskDescription() {
            return "testing the result extraction";
        }

        @Override
        public RetryPolicy transientProviderFailureRetryPolicy() {
            return IMMEDIATE_RETRIES;
        }
    }

    record OtherResult(String value) implements FinalResult {
    }

    interface InheritedAgentType<R extends FinalResult> extends GenericAiAgent<R> {
    }

    static class InheritingAgent implements InheritedAgentType<TestResult> {
        @Override
        public String getAgentTaskDescription() {
            return "testing the result type of an inherited agent type";
        }
    }

    @Nested
    class ProviderFailuresTests {
        @ParameterizedTest
        @ValueSource(ints = {404, 429, 500, 502, 503, 504})
        void isTransient_shouldBeTrue_forARetryableStatusOfTheProvider(int status) {
            assertThat(ProviderFailures.isTransient(new InternalServerException(new HttpException(status, "failure")))).isTrue();
        }

        @ParameterizedTest
        @ValueSource(ints = {400, 401, 403, 408, 422, 501})
        void isTransient_shouldBeFalse_forAnyOtherStatusOfTheProvider(int status) {
            assertThat(ProviderFailures.isTransient(new RuntimeException(new HttpException(status, "failure")))).isFalse();
        }

        @Test
        void isTransient_shouldBeFalse_forATimeoutStatusThatTheClientMapsToATimeout() {
            assertThat(ProviderFailures.isTransient(new TimeoutException(new HttpException(408, "request timeout")))).isFalse();
        }

        @Test
        void isTransient_shouldBeTrue_forATransportError() {
            assertThat(ProviderFailures.isTransient(new RuntimeException(new ConnectException("refused")))).isTrue();
            assertThat(ProviderFailures.isTransient(new RuntimeException(new HttpTimeoutException("timed out")))).isTrue();
            assertThat(ProviderFailures.isTransient(new TimeoutException("timed out"))).isTrue();
        }

        @Test
        void isTransient_shouldBeFalse_forAFailureThatIsNoProviderError() {
            assertThat(ProviderFailures.isTransient(new IllegalStateException("bug"))).isFalse();
            assertThat(ProviderFailures.isTransient(new BudgetExceededException("Token budget exceeded"))).isFalse();
            assertThat(ProviderFailures.isTransient(new PromptGuardException("flagged", new IOException("guard down")))).isFalse();
        }

        @Test
        void isTransient_shouldBeFalse_whenTheMcpServerCannotBeReached_whileAModelConnectErrorStaysTransient() {
            var mcpConnectFailure = new McpSessionException("MCP connection failed", new RuntimeException(new ConnectException("refused")));

            assertThat(ProviderFailures.isTransient(new RuntimeException(mcpConnectFailure))).isFalse();
            assertThat(ProviderFailures.isTransient(new ConnectException("model endpoint unreachable"))).isTrue();
        }

        @Test
        void isTransient_shouldBeTrue_whenEveryFailureOfAGroupIsTransient() {
            var failure = new RateLimitException(new HttpException(429, "slow down"));
            failure.addSuppressed(new RuntimeException(new ConnectException("refused")));

            assertThat(ProviderFailures.isTransient(failure)).isTrue();
        }

        @Test
        void isTransient_shouldBeFalse_whenOneFailureOfAGroupIsNotTransient() {
            var failure = new RateLimitException(new HttpException(429, "slow down"));
            failure.addSuppressed(new IllegalArgumentException("invalid tool arguments"));

            assertThat(ProviderFailures.isTransient(failure)).isFalse();
        }
    }
}