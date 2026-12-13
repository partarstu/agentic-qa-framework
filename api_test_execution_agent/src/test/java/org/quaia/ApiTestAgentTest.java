// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import jakarta.inject.Provider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.agents.ApiPreconditionActionAgent;
import org.quaia.agents.ApiTestStepActionAgent;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.security.SecretRegistry;
import org.quaia.core.utils.LogCapture;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.PRECONDITION;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.TEST_STEP;

class ApiTestAgentTest {

    @AfterEach
    void resetSecretRegistry() {
        SecretRegistry.global().reset(Pattern.compile("(?!)"));
    }

    @Test
    void executeTestCase_shouldReturnErrorResultWithCapturedLogs_whenExecutionThrows() {
        ApiTestAgentConfig config = mock(ApiTestAgentConfig.class);
        TestExecutionContext testExecutionContext = mock(TestExecutionContext.class);
        LogCapture logCapture = mock(LogCapture.class);
        @SuppressWarnings("unchecked")
        Provider<ApiPreconditionActionAgent> preconditionActionAgentProvider = mock(Provider.class);
        @SuppressWarnings("unchecked")
        Provider<ApiTestStepActionAgent> testStepActionAgentProvider = mock(Provider.class);
        var testCase = new TestCase("Broken run", List.of(new Precondition("the service is reachable", List.of())), List.of(),
                List.of(new TestStep("call it", null, null)));
        when(preconditionActionAgentProvider.get()).thenThrow(new IllegalStateException("no agent available"));
        when(logCapture.getLogs()).thenReturn(List.of("Log before the failure"));
        ApiTestAgent agent = new ApiTestAgent(config, testExecutionContext, logCapture,
                preconditionActionAgentProvider, testStepActionAgentProvider);

        TestExecutionResult result = agent.executeTestCase(testCase);

        assertThat(result.testExecutionStatus()).isEqualTo(TestExecutionResult.TestExecutionStatus.ERROR);
        assertThat(result.generalErrorMessage()).contains("Unexpected error during test case execution");
        assertThat(result.logs()).contains("Log before the failure");
        verify(logCapture).stop();
    }

    @Test
    void executeTestCase_shouldReturnAnErrorResultWithoutLoggingAnError_whenTheExecutionIsCancelled() {
        LogCapture logCapture = mock(LogCapture.class);
        @SuppressWarnings("unchecked")
        Provider<ApiPreconditionActionAgent> preconditionActionAgentProvider = mock(Provider.class);
        var testCase = new TestCase("Cancelled run", List.of(new Precondition("the service is reachable", List.of())), List.of(),
                List.of(new TestStep("call it", null, null)));
        var cancellation = new CancellationException("The task was cancelled");
        when(preconditionActionAgentProvider.get()).thenThrow(cancellation);
        ApiTestAgent agent = new ApiTestAgent(mock(ApiTestAgentConfig.class), mock(TestExecutionContext.class), logCapture, preconditionActionAgentProvider, mock());

        var result = new AtomicReference<TestExecutionResult>();

        var logged = loggedMessagesOf(ApiTestAgent.class, () -> result.set(agent.executeTestCase(testCase)));

        assertThat(result.get().testExecutionStatus()).isEqualTo(TestExecutionResult.TestExecutionStatus.ERROR);
        assertThat(logged).contains("The execution of the API test case 'Cancelled run' was cancelled: The task was cancelled")
                .noneMatch(message -> message.startsWith("Unexpected error"));
        verify(logCapture).stop();
    }

    @Test
    void executeTestCase_shouldEndWithAnErrorResultWithoutLoggingAnError_whenAStepIsCancelled() {
        TestExecutionContext testExecutionContext = mock(TestExecutionContext.class);
        when(testExecutionContext.getEventEmitter()).thenReturn(StreamingEventEmitter.NOOP);
        var cancellation = new CancellationException("The model run for executing a test step was cancelled.");
        var testStepActionAgent = mock(ApiTestStepActionAgent.class);
        when(testStepActionAgent.executeWithRetry(any(), any(), any())).thenThrow(cancellation);
        @SuppressWarnings("unchecked")
        Provider<ApiTestStepActionAgent> testStepActionAgentProvider = mock(Provider.class);
        when(testStepActionAgentProvider.get()).thenReturn(testStepActionAgent);
        var testCase = new TestCase("Cancelled step", List.of(), List.of(), List.of(new TestStep("call it", null, null)));
        ApiTestAgent agent = new ApiTestAgent(mock(ApiTestAgentConfig.class), testExecutionContext, mock(LogCapture.class), mock(), testStepActionAgentProvider);

        var result = new AtomicReference<TestExecutionResult>();

        var logged = loggedMessagesOf(ApiTestAgent.class, () -> result.set(agent.executeTestCase(testCase)));

        assertThat(result.get().testExecutionStatus()).isEqualTo(TestExecutionResult.TestExecutionStatus.ERROR);
        verify(testExecutionContext, never()).addStepResult(any());
        assertThat(logged).noneMatch(message -> message.startsWith("Unexpected error"));
    }

    @Test
    void executeTestCase_shouldSeedTheDataTableAndStartThePreconditionStepInTheContext() {
        ApiTestAgentConfig config = mock(ApiTestAgentConfig.class);
        TestExecutionContext testExecutionContext = mock(TestExecutionContext.class);
        LogCapture logCapture = mock(LogCapture.class);
        @SuppressWarnings("unchecked")
        Provider<ApiPreconditionActionAgent> preconditionActionAgentProvider = mock(Provider.class);
        @SuppressWarnings("unchecked")
        Provider<ApiTestStepActionAgent> testStepActionAgentProvider = mock(Provider.class);
        var dataTable = List.of(new DataEntry("user", "admin"));
        var testCase = new TestCase("Seeded run", List.of(new Precondition("the service is reachable", List.of("token=abc"))),
                dataTable, List.of(new TestStep("call it", null, null)));
        when(preconditionActionAgentProvider.get()).thenReturn(mock(ApiPreconditionActionAgent.class));
        ApiTestAgent agent = new ApiTestAgent(config, testExecutionContext, logCapture,
                preconditionActionAgentProvider, testStepActionAgentProvider);

        agent.executeTestCase(testCase);

        var inOrder = inOrder(testExecutionContext);
        inOrder.verify(testExecutionContext).seedFromDataTable(dataTable);
        inOrder.verify(testExecutionContext).startStep(PRECONDITION, "the service is reachable", List.of("token=abc"));
    }

    @Test
    void executeTestCase_shouldStartTheTestStepInTheContext() {
        ApiTestAgentConfig config = mock(ApiTestAgentConfig.class);
        TestExecutionContext testExecutionContext = mock(TestExecutionContext.class);
        @SuppressWarnings("unchecked")
        Provider<ApiPreconditionActionAgent> preconditionActionAgentProvider = mock(Provider.class);
        @SuppressWarnings("unchecked")
        Provider<ApiTestStepActionAgent> testStepActionAgentProvider = mock(Provider.class);
        var testCase = new TestCase("Step run", List.of(), List.of(), List.of(new TestStep("call it", List.of("page=1"), null)));
        when(testStepActionAgentProvider.get()).thenReturn(mock(ApiTestStepActionAgent.class));
        ApiTestAgent agent = new ApiTestAgent(config, testExecutionContext,
                mock(LogCapture.class), preconditionActionAgentProvider, testStepActionAgentProvider);

        agent.executeTestCase(testCase);

        verify(testExecutionContext).startStep(TEST_STEP, "call it", List.of("page=1"));
    }

    @Test
    void buildPreconditionUserMessage_shouldRenderThePreconditionItsDataAndTheContextAsSections() {
        var message = ApiTestAgent.buildPreconditionUserMessage("An order exists", List.of("user=admin", "tenant=staging"),
                "[ {\"name\" : \"orderId\"} ]");

        assertThat(message).isEqualTo("""
                ## Precondition
                An order exists

                ## Data relevant to this precondition
                - user=admin
                - tenant=staging

                ## Test execution context data
                [ {"name" : "orderId"} ]""");
    }

    @Test
    void buildTestStepUserMessage_shouldLeaveOutTheBlankSectionsAndKeepPlaceholdersVerbatim() {
        var message = ApiTestAgent.buildTestStepUserMessage("GET /orders/{{orderId}}", "", List.of(), "");

        assertThat(message).isEqualTo("## Test step action\nGET /orders/{{orderId}}");
    }

    @Test
    void buildTestStepUserMessage_shouldRenderEveryPartAsItsOwnSection() {
        var message = ApiTestAgent.buildTestStepUserMessage("GET /orders", "Status 200\n## injected", List.of("page=1"),
                "[ {\"name\" : \"token\"} ]");

        assertThat(message).isEqualTo("""
                ## Test step action
                GET /orders

                ## Expected results to verify
                Status 200
                \\## injected

                ## Data related to the test step
                - page=1

                ## Test execution context data
                [ {"name" : "token"} ]""");
    }
}
