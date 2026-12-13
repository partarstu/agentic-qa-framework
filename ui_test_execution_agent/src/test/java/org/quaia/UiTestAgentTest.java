// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.agents.UiPreconditionActionAgent;
import org.quaia.agents.UiPreconditionVerificationAgent;
import org.quaia.agents.UiTestStepActionAgent;
import org.quaia.agents.UiTestStepVerificationAgent;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.knowledge_graph.model.node.ExecutionRun.ExecutionMode;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;
import org.quaia.utils.UiCommonUtils;
import org.quaia.core.utils.CommonUtils;
import org.quaia.utils.ScreenRecorder;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.utils.LogCapture;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.knowledge_graph.KnowledgeBasedExecutionOrchestrator;
import org.quaia.knowledge_graph.service.*;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.model.VisualStateHolder;
import org.quaia.knowledge_graph.model.node.ExecutionRun;
import org.quaia.panel.OperatorPromptInterruptedException;
import org.quaia.panel.OperatorPrompts;
import org.quaia.panel.RunObserver;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;

@ExtendWith(MockitoExtension.class)
@SuppressWarnings("unchecked")
class UiTestAgentTest {

    private UiTestAgent uiTestAgent;

    @Mock
    private KnowledgeBasedExecutionOrchestrator knowledgeBasedExecutionOrchestrator;
    @Mock
    private KnowledgeService mockKnowledgeService;
    @Mock
    private UiTestAgentConfig configMock;
    @Mock
    private TestExecutionContext mockContext;
    @Mock
    private VisualStateHolder mockVisualState;
    @Mock
    private ScreenRecorder mockScreenRecorder;
    @Mock
    private LogCapture mockLogCapture;
    @Mock
    private ExecutionStateTracker mockStateTracker;
    @Mock
    private RunObserver mockRunObserver;
    @Mock
    private OperatorPrompts mockOperatorPrompts;
    @Mock
    private ExecutionRunService mockExecutionRunService;

    @Mock
    private UiPreconditionActionAgent preconditionActionAgentMock;
    @Mock
    private UiPreconditionVerificationAgent preconditionVerificationAgentMock;
    @Mock
    private UiTestStepActionAgent uiTestStepActionAgentMock;
    @Mock
    private UiTestStepVerificationAgent uiTestStepVerificationAgentMock;

    private final BufferedImage screenshot = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);

    private MockedStatic<UiCommonUtils> commonUtilsMockedStatic;
    private MockedStatic<CommonUtils> coreUtilsMockedStatic;

    @BeforeEach
    void setUp() {
        commonUtilsMockedStatic = mockStatic(UiCommonUtils.class);
        coreUtilsMockedStatic = mockStatic(CommonUtils.class);

        lenient().when(configMock.isFullyUnattended()).thenReturn(true);
        lenient().when(configMock.getExecutionMode()).thenReturn(ExecutionMode.UNATTENDED);
        lenient().when(configMock.getActionRetryPolicy()).thenReturn(new RetryPolicy(3, 100, 5000));
        lenient().when(configMock.getVerificationRetryPolicy()).thenReturn(new RetryPolicy(3, 100, 5000));
        lenient().when(mockContext.outcome()).thenCallRealMethod();
        lenient().when(mockContext.hasPreconditionFailures()).thenCallRealMethod();

        commonUtilsMockedStatic.when(UiCommonUtils::captureScreen).thenReturn(screenshot);
        coreUtilsMockedStatic.when(() -> CommonUtils.sleepMillis(anyLong())).thenAnswer(invocation -> null);

        uiTestAgent = new UiTestAgent(knowledgeBasedExecutionOrchestrator, mockKnowledgeService,
                configMock, mockContext,
                mockScreenRecorder, mockLogCapture, mockStateTracker, mockVisualState, mockRunObserver, mockOperatorPrompts,
                mockExecutionRunService);
    }

    @AfterEach
    void tearDown() {
        commonUtilsMockedStatic.close();
        coreUtilsMockedStatic.close();
    }

    @Test
    @DisplayName("Single test step with action and successful verification")
    void singleStepActionAndVerificationSuccess() {
        // Given
        TestStep step = new TestStep("Perform Action", null, "Verify Result");
        TestCase testCase = new TestCase("Single Step Success", null, List.of(), List.of(step));

        // When
        TestExecutionResult result = uiTestAgent.executeTestCase(testCase);

        // Then
        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        verify(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(eq(mockContext), eq(testCase), eq(0), eq(mockStateTracker));
    }

    @Test
    @DisplayName("The test case data table is seeded into the execution context before the first item runs")
    void dataTableIsSeededIntoTheContext() {
        // Given
        TestStep step = new TestStep("Perform Action", null, "Verify Result");
        var dataTable = List.of(new DataEntry("user", "admin"));
        TestCase testCase = new TestCase("Data table", null, dataTable, List.of(step));

        // When
        uiTestAgent.executeTestCase(testCase);

        // Then
        var inOrder = inOrder(mockContext, knowledgeBasedExecutionOrchestrator);
        inOrder.verify(mockContext).seedFromDataTable(dataTable);
        inOrder.verify(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("The run observer learns about the test case after the data table is seeded and before the first item runs")
    void runObserverIsToldAboutTheTestCaseAfterSeeding() {
        TestStep step = new TestStep("Perform Action", null, "Verify Result");
        TestCase testCase = new TestCase("Observed", null, List.of(new DataEntry("password", "secret")), List.of(step));

        uiTestAgent.executeTestCase(testCase);

        var inOrder = inOrder(mockContext, mockRunObserver, knowledgeBasedExecutionOrchestrator);
        inOrder.verify(mockContext).seedFromDataTable(testCase.testData());
        inOrder.verify(mockRunObserver).taskStarted(testCase);
        inOrder.verify(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("Precondition execution fails")
    void preconditionExecutionFails() {
        // Given
        String precondition = "Precondition 1";
        TestCase testCase = new TestCase("Precondition Fail", List.of(new Precondition(precondition, List.of())), List.of(),
                List.of(new TestStep("Dummy Step", null, null)));

        doAnswer(invocation -> {
            TestExecutionContext ctx = invocation.getArgument(0);
            ctx.addPreconditionResult(new PreconditionResult("Precondition 1", false, "Precondition failed",
                    screenshot, java.time.Instant.now(), java.time.Instant.now()));
            return null;
        }).when(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());
        
        when(mockContext.getPreconditionExecutionHistory()).thenReturn(List.of(
                new PreconditionResult("Precondition 1", false, "Precondition failed", screenshot,
                        java.time.Instant.now(), java.time.Instant.now())
        ));

        // When
        TestExecutionResult result = uiTestAgent.executeTestCase(testCase);

        // Then
        assertThat(result.testExecutionStatus()).isEqualTo(TestExecutionStatus.ERROR);
    }

    @Test
    @DisplayName("Execution result contains SystemInfo and logs")
    void executionResultContainsSystemInfoAndLogs() {
        // Given
        TestStep step = new TestStep("Action", null, null);
        TestCase testCase = new TestCase("System Info Test", null, List.of(), List.of(step));
        when(mockLogCapture.getLogs()).thenReturn(List.of("Log 1"));
        when(configMock.getTestBrowser()).thenReturn("Firefox 140");
        when(configMock.getTestEnvironment()).thenReturn("QA Staging");

        // When
        TestExecutionResult result = uiTestAgent.executeTestCase(testCase);

        // Then
        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(result.systemInfo().browser()).isEqualTo("Firefox 140");
        assertThat(result.systemInfo().environment()).isEqualTo("QA Staging");
        assertThat(result.logs()).contains("Log 1");
    }

    @Test
    @DisplayName("Knowledge-based execution failure returns error")
    void knowledgeBasedExecutionFailureReturnsError() {
        // Given
        TestStep step = new TestStep("UNKNOWN_ACTION", null, null);
        TestCase testCase = new TestCase("Knowledge Failure Test", null, List.of(), List.of(step));

        doThrow(new DatabaseConnectionException("Neo4j is not reachable", null))
                .when(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());

        // When
        TestExecutionResult result = uiTestAgent.executeTestCase(testCase);

        // Then
        assertThat(result.testExecutionStatus()).isEqualTo(TestExecutionStatus.ERROR);
        assertThat(result.generalErrorMessage()).contains("Knowledge-based execution error");
        assertThat(result.generalErrorMessage()).contains("Neo4j is not reachable");
    }

    @Test
    @DisplayName("A cancelled knowledge-based execution ends with an error result and logs no error")
    void cancelledKnowledgeBasedExecutionLogsNoError() {
        TestCase testCase = new TestCase("Cancelled Test", null, List.of(), List.of(new TestStep("Action", null, null)));
        coreUtilsMockedStatic.when(() -> CommonUtils.rethrowIfCancelled(anyString(), any())).thenCallRealMethod();
        coreUtilsMockedStatic.when(() -> CommonUtils.isCancellation(any())).thenCallRealMethod();
        doThrow(new CancellationException("The model run for executing a test step was cancelled."))
                .when(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());
        var logger = (Logger) LoggerFactory.getLogger(UiTestAgent.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        TestExecutionResult result;
        try {
            result = uiTestAgent.executeTestCase(testCase);
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(result.testExecutionStatus()).isEqualTo(TestExecutionStatus.ERROR);
        assertThat(appender.list).noneMatch(event -> event.getLevel() == Level.ERROR)
                .anyMatch(event -> event.getFormattedMessage().startsWith("The execution of the test case was cancelled"));
    }

    @Test
    @DisplayName("An unexpected failure still reports the captured logs and the recording")
    void unexpectedFailureStillReportsCapturedLogsAndRecording() {
        when(configMock.isFullyUnattended()).thenReturn(false);
        TestCase testCase = new TestCase("Unexpected Failure Test", null, List.of(), List.of(new TestStep("Action", null, null)));
        when(mockLogCapture.getLogs()).thenReturn(List.of("Log before the failure"));
        when(mockScreenRecorder.getCurrentRecordingPath()).thenReturn("videos/run.mp4");

        when(mockOperatorPrompts.selectStartingStep(testCase.testSteps())).thenThrow(new IllegalStateException("dialog blew up"));

        var result = uiTestAgent.executeTestCase(testCase);

        assertThat(result.testExecutionStatus()).isEqualTo(TestExecutionStatus.ERROR);
        assertThat(result.logs()).contains("Log before the failure");
        assertThat(result.videoPath()).isEqualTo("videos/run.mp4");
    }

    @Test
    void executeTestCase_shouldStartFromTheStepTheOperatorSelects_whenSupervised() {
        when(configMock.isFullyUnattended()).thenReturn(false);
        var steps = List.of(new TestStep("Open", null, null), new TestStep("Save", null, null));
        TestCase testCase = new TestCase("Supervised Start", null, List.of(), steps);
        when(mockOperatorPrompts.selectStartingStep(steps)).thenReturn(1);

        uiTestAgent.executeTestCase(testCase);

        verify(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), eq(testCase), eq(1), any());
    }

    @Test
    void executeTestCase_shouldStartTheRunHistory_andFinishItAsPassed_whenTheRunPasses() {
        TestCase testCase = new TestCase("Run History", null, List.of(), List.of(new TestStep("Action", null, null)));

        uiTestAgent.executeTestCase(testCase);

        var order = inOrder(mockRunObserver, mockExecutionRunService, knowledgeBasedExecutionOrchestrator);
        order.verify(mockRunObserver).taskStarted(testCase);
        order.verify(mockExecutionRunService).start("Run History");
        order.verify(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());
        order.verify(mockExecutionRunService).finish(ExecutionRun.Status.PASSED);
    }

    @Test
    void executeTestCase_shouldFinishTheRunHistoryAsFailed_whenAStepFails() {
        TestCase testCase = new TestCase("Run History", null, List.of(), List.of(new TestStep("Action", null, null)));
        when(mockContext.getTestStepExecutionHistory()).thenReturn(List.of(new TestStepResult(new TestStep("Action", null, null),
                TestStepResultStatus.FAILURE, "Not saved", null, null, Instant.now(), Instant.now())));

        uiTestAgent.executeTestCase(testCase);

        verify(mockExecutionRunService).finish(ExecutionRun.Status.FAILED);
    }

    @Test
    void executeTestCase_shouldFinishTheRunHistoryWithAnError_whenTheKnowledgeFlowFails() {
        TestCase testCase = new TestCase("Run History", null, List.of(), List.of(new TestStep("Action", null, null)));
        doThrow(new DatabaseConnectionException("Neo4j is not reachable", null))
                .when(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());

        uiTestAgent.executeTestCase(testCase);

        verify(mockExecutionRunService).finish(ExecutionRun.Status.ERROR);
    }

    @Test
    void executeTestCase_shouldFinishTheRunHistoryWithAnError_whenTheStepSelectionFails() {
        when(configMock.isFullyUnattended()).thenReturn(false);
        TestCase testCase = new TestCase("Run History", null, List.of(), List.of(new TestStep("Action", null, null)));
        when(mockOperatorPrompts.selectStartingStep(testCase.testSteps())).thenThrow(new IllegalStateException("dialog blew up"));

        uiTestAgent.executeTestCase(testCase);

        verify(mockExecutionRunService).finish(ExecutionRun.Status.ERROR);
    }

    @Test
    void executeTestCase_shouldFinishTheRunHistoryAsAborted_whenTheRunIsInterrupted() {
        TestCase testCase = new TestCase("Run History", null, List.of(), List.of(new TestStep("Action", null, null)));
        doAnswer(_ -> {
            Thread.currentThread().interrupt();
            throw new OperatorPromptInterruptedException("cancelled");
        }).when(knowledgeBasedExecutionOrchestrator).executeBasedOnKnowledge(any(), any(), anyInt(), any());

        try {
            uiTestAgent.executeTestCase(testCase);
        } finally {
            Thread.interrupted();
        }

        verify(mockExecutionRunService).finish(ExecutionRun.Status.ABORTED);
    }

    @Test
    void executeTestCase_shouldNotStartTheRunHistory_whenTheScreenCaptureFailsToStart() {
        TestCase testCase = new TestCase("Run History", null, List.of(), List.of(new TestStep("Action", null, null)));
        doThrow(new IllegalStateException("no display")).when(mockScreenRecorder).beginScreenCapture();

        var result = uiTestAgent.executeTestCase(testCase);

        assertThat(result.testExecutionStatus()).isEqualTo(TestExecutionStatus.ERROR);
        verifyNoInteractions(mockExecutionRunService);
    }
}
