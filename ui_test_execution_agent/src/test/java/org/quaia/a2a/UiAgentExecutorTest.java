// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import io.avaje.inject.BeanScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiAgentRequestScopeFactory;
import org.quaia.UiTestAgent;
import org.quaia.UiTestAgentConfig;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.SystemInfo;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.utils.JsonMappers;
import org.quaia.model.VisualStateHolder.VisualState;
import org.quaia.panel.RunObserver;
import org.quaia.utils.UiCommonUtils;

import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;

@ExtendWith(MockitoExtension.class)
class UiAgentExecutorTest {
    private static final BufferedImage SCREENSHOT = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
    private static final TestCase TEST_CASE = new TestCase("Login", List.of(), List.of(),
            List.of(new TestStep("Click Login", List.of(), "The dashboard is shown")));

    @Test
    void executeTestCase_shouldDelegateToRequestScopedUiTestAgent_withTheObservedEmitter_andReportTheResult() {
        UiAgentRequestScopeFactory requestScopeFactory = mock(UiAgentRequestScopeFactory.class);
        BeanScope requestScope = mock(BeanScope.class);
        UiTestAgent uiTestAgent = mock(UiTestAgent.class);
        RunObserver runObserver = mock(RunObserver.class);
        StreamingEventEmitter observedEmitter = mock(StreamingEventEmitter.class);
        UiAgentExecutor executor = executor(requestScopeFactory, runObserver);
        TestExecutionResult expectedResult = mock(TestExecutionResult.class);

        when(runObserver.observe(StreamingEventEmitter.NOOP)).thenReturn(observedEmitter);
        when(requestScopeFactory.create(any(VisualState.class), eq(observedEmitter))).thenReturn(requestScope);
        when(requestScope.get(UiTestAgent.class)).thenReturn(uiTestAgent);
        when(uiTestAgent.executeTestCase(TEST_CASE)).thenReturn(expectedResult);

        try (MockedStatic<UiCommonUtils> commonUtils = mockStatic(UiCommonUtils.class)) {
            commonUtils.when(UiCommonUtils::captureScreen).thenReturn(SCREENSHOT);

            TestExecutionResult result = executor.executeTestCase(TEST_CASE, StreamingEventEmitter.NOOP);

            assertThat(result).isSameAs(expectedResult);
            verify(uiTestAgent).executeTestCase(TEST_CASE);
            verify(requestScope).close();
            verify(runObserver).taskFinished(expectedResult);
            verify(runObserver, never()).taskAborted();
        }
    }

    @Test
    void executeTestCase_shouldReportTheTaskAborted_whenTheRunThrows() {
        UiAgentRequestScopeFactory requestScopeFactory = mock(UiAgentRequestScopeFactory.class);
        BeanScope requestScope = mock(BeanScope.class);
        UiTestAgent uiTestAgent = mock(UiTestAgent.class);
        RunObserver runObserver = mock(RunObserver.class);
        UiAgentExecutor executor = executor(requestScopeFactory, runObserver);

        when(runObserver.observe(any())).thenReturn(StreamingEventEmitter.NOOP);
        when(requestScopeFactory.create(any(VisualState.class), any(StreamingEventEmitter.class))).thenReturn(requestScope);
        when(requestScope.get(UiTestAgent.class)).thenReturn(uiTestAgent);
        when(uiTestAgent.executeTestCase(TEST_CASE)).thenThrow(new IllegalStateException("boom"));

        try (MockedStatic<UiCommonUtils> commonUtils = mockStatic(UiCommonUtils.class)) {
            commonUtils.when(UiCommonUtils::captureScreen).thenReturn(SCREENSHOT);

            assertThatThrownBy(() -> executor.executeTestCase(TEST_CASE, StreamingEventEmitter.NOOP))
                    .isInstanceOf(IllegalStateException.class);

            verify(runObserver).taskAborted();
            verify(runObserver, never()).taskFinished(any());
        }
    }

    @Test
    void executeTestCase_shouldReportTheTaskAborted_whenTheTaskWasCancelled_evenThoughTheRunReturnedAResult() {
        UiAgentRequestScopeFactory requestScopeFactory = mock(UiAgentRequestScopeFactory.class);
        BeanScope requestScope = mock(BeanScope.class);
        UiTestAgent uiTestAgent = mock(UiTestAgent.class);
        RunObserver runObserver = mock(RunObserver.class);
        UiAgentExecutor executor = executor(requestScopeFactory, runObserver);
        RequestContext requestContext = mock(RequestContext.class);
        Task task = mock(Task.class);
        when(requestContext.getTask()).thenReturn(task);
        when(requestContext.getTaskId()).thenReturn("task-1");
        when(requestContext.getMessage()).thenReturn(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.of(new DataPart(JsonMappers.toData(TEST_CASE)))).messageId("m-1").build());
        when(task.status()).thenReturn(new TaskStatus(TaskState.TASK_STATE_WORKING, null, null));
        AgentEmitter emitter = mock(AgentEmitter.class);

        when(runObserver.observe(any())).thenReturn(StreamingEventEmitter.NOOP);
        when(requestScopeFactory.create(any(VisualState.class), any(StreamingEventEmitter.class))).thenReturn(requestScope);
        when(requestScope.get(UiTestAgent.class)).thenReturn(uiTestAgent);
        when(uiTestAgent.executeTestCase(TEST_CASE)).thenAnswer(_ -> {
            executor.cancel(requestContext, mock(AgentEmitter.class));
            return mock(TestExecutionResult.class);
        });

        try (MockedStatic<UiCommonUtils> commonUtils = mockStatic(UiCommonUtils.class)) {
            commonUtils.when(UiCommonUtils::captureScreen).thenReturn(SCREENSHOT);

            executor.execute(requestContext, emitter);

            verify(runObserver).taskAborted();
            verify(runObserver, never()).taskFinished(any());
            verify(emitter, never()).complete(any(Message.class));
            assertThat(Thread.currentThread().isInterrupted()).isFalse();
        }
    }

    @Test
    void buildStepArtifactParts_shouldAddScreenshotPart_whenStepHasScreenshot() {
        UiAgentExecutor executor = executor(mock(UiAgentRequestScopeFactory.class), mock(RunObserver.class));
        BufferedImage screenshot = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        TestStepResult stepResult = new TestStepResult(new TestStep("click the button", null, null),
                SUCCESS, null, "done", screenshot, Instant.now(), Instant.now());

        List<Part<?>> parts = executor.buildStepArtifactParts(stepResult);

        assertThat(parts).hasSize(1);
        assertThat(parts.getFirst()).isInstanceOf(FilePart.class);
    }

    @Test
    void buildStepArtifactParts_shouldBeEmpty_whenStepHasNoScreenshot() {
        UiAgentExecutor executor = executor(mock(UiAgentRequestScopeFactory.class), mock(RunObserver.class));
        TestStepResult stepResult = new TestStepResult(new TestStep("click the button", null, null),
                SUCCESS, null, "done", null, Instant.now(), Instant.now());

        assertThat(executor.buildStepArtifactParts(stepResult)).isEmpty();
    }

    @Test
    void buildFinalArtifactParts_shouldBeEmpty_whenResultHasNoScreenshot() {
        UiAgentExecutor executor = executor(mock(UiAgentRequestScopeFactory.class), mock(RunObserver.class));
        TestExecutionResult result = mock(TestExecutionResult.class);
        when(result.screenshot()).thenReturn(null);

        assertThat(executor.buildFinalArtifactParts(result)).isEmpty();
    }

    @Test
    void buildFinalArtifactParts_shouldContainOnlyGeneralScreenshot_withoutRebundlingStepScreenshots() {
        UiAgentExecutor executor = executor(mock(UiAgentRequestScopeFactory.class), mock(RunObserver.class));
        BufferedImage screenshot = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        TestExecutionResult result = mock(TestExecutionResult.class);
        when(result.testCaseName()).thenReturn("sample test");
        when(result.screenshot()).thenReturn(screenshot);

        List<Part<?>> parts = executor.buildFinalArtifactParts(result);

        assertThat(parts).hasSize(1);
        assertThat(parts.getFirst()).isInstanceOf(FilePart.class);
    }

    @Test
    void execute_shouldStreamTheStepAsStepRunJsonWithItsScreenshot_andCompleteWithTheRunAsTestCaseRunJson() throws Exception {
        UiAgentRequestScopeFactory requestScopeFactory = mock(UiAgentRequestScopeFactory.class);
        BeanScope requestScope = mock(BeanScope.class);
        UiTestAgent uiTestAgent = mock(UiTestAgent.class);
        RunObserver runObserver = mock(RunObserver.class);
        UiAgentExecutor executor = executor(requestScopeFactory, runObserver);
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getTaskId()).thenReturn("task-1");
        when(requestContext.getMessage()).thenReturn(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.of(new DataPart(JsonMappers.toData(TEST_CASE)))).messageId("m-1").build());
        AgentEmitter emitter = mock(AgentEmitter.class);
        when(emitter.newAgentMessage(anyList(), any())).thenAnswer(invocation -> Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(invocation.<List<Part<?>>>getArgument(0)).messageId("m-2").build());
        var start = Instant.parse("2026-11-18T08:05:03Z");
        var step = new TestStepResult(new TestStep("Click Login", List.of(), "The dashboard is shown"), SUCCESS, null,
                "The dashboard is shown", SCREENSHOT, start, start);
        var result = new TestExecutionResult("Login", PASSED, List.of(), List.of(step), start, start, null,
                new SystemInfo("PC", "Windows 11", "Chrome 140", null), List.of("a log line"), SCREENSHOT, "videos/run.mp4");
        var streamedEmitter = new AtomicReference<StreamingEventEmitter>();
        when(runObserver.observe(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(requestScopeFactory.create(any(VisualState.class), any(StreamingEventEmitter.class))).thenAnswer(invocation -> {
            streamedEmitter.set(invocation.getArgument(1));
            return requestScope;
        });
        when(requestScope.get(UiTestAgent.class)).thenReturn(uiTestAgent);
        when(uiTestAgent.executeTestCase(TEST_CASE)).thenAnswer(_ -> {
            streamedEmitter.get().emitStepResult(step);
            return result;
        });

        try (MockedStatic<UiCommonUtils> commonUtils = mockStatic(UiCommonUtils.class)) {
            commonUtils.when(UiCommonUtils::captureScreen).thenReturn(SCREENSHOT);

            executor.execute(requestContext, emitter);
        }

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> stepParts = ArgumentCaptor.forClass(List.class);
        verify(emitter).addArtifact(stepParts.capture(), isNull(), eq("testStepResult"), isNull());
        assertThat(stepParts.getValue()).hasSize(2).last().isInstanceOf(FilePart.class);
        var stepJson = ((TextPart) stepParts.getValue().getFirst()).text();
        assertThat(JsonMappers.fromJson(stepJson, StepRun.class)).isEqualTo(StepRun.of(step));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> finalParts = ArgumentCaptor.forClass(List.class);
        verify(emitter).addArtifact(finalParts.capture(), isNull(), eq("agentExecutionResult"), isNull());
        var resultJson = ((TextPart) finalParts.getValue().getFirst()).text();
        assertThat(resultJson).isEqualTo(JsonMappers.toJson(TestCaseRun.of(result))).doesNotContain("videos/run.mp4")
                .contains("\"systemDescription\":\"Device: PC, OS: Windows 11, Browser: Chrome 140\"");
        assertThat(finalParts.getValue()).hasSize(3);
        verify(emitter).complete(any(Message.class));
    }

    private static UiAgentExecutor executor(UiAgentRequestScopeFactory requestScopeFactory, RunObserver runObserver) {
        var config = mock(UiTestAgentConfig.class);
        when(config.getModelName()).thenReturn("google-gla:gemini-3.8-flash");
        when(config.telemetry()).thenReturn(new TelemetrySettings(null, null, new ModelPricing(Map.of())));
        return new UiAgentExecutor(requestScopeFactory, runObserver, mock(BudgetManager.class), mock(GenAiMetrics.class),
                mock(AgentCard.class), config);
    }
}
