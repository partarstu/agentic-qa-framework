// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.SystemInfo;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.utils.LogCapture;
import org.quaia.knowledge_graph.KnowledgeBasedExecutionOrchestrator;
import org.quaia.knowledge_graph.model.node.ExecutionRun;
import org.quaia.knowledge_graph.service.ExecutionRunService;
import org.quaia.knowledge_graph.service.ExecutionStateTracker;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.model.VisualStateHolder;
import org.quaia.panel.OperatorPrompts;
import org.quaia.panel.RunObserver;
import org.quaia.utils.ScreenRecorder;

import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;

import static java.time.Instant.now;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.utils.CommonUtils.isCancellation;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;
import static org.quaia.utils.UiCommonUtils.captureScreen;

@UiAgentRequestScope
public class UiTestAgent {
    private static final Logger LOG = LoggerFactory.getLogger(UiTestAgent.class);
    private static final String DEFAULT_DEVICE = "PC";

    private final KnowledgeBasedExecutionOrchestrator knowledgeBasedExecutionOrchestrator;
    private final KnowledgeService knowledgeService;
    private final UiTestAgentConfig uiTestAgentConfig;
    private final TestExecutionContext context;
    private final ScreenRecorder screenRecorder;
    private final LogCapture logCapture;
    private final ExecutionStateTracker stateTracker;
    private final VisualStateHolder visualState;
    private final RunObserver runObserver;
    private final OperatorPrompts operatorPrompts;
    private final ExecutionRunService executionRunService;

    public UiTestAgent(KnowledgeBasedExecutionOrchestrator knowledgeBasedExecutionOrchestrator,
                       KnowledgeService knowledgeService,
                       UiTestAgentConfig uiTestAgentConfig,
                       TestExecutionContext context,
                       ScreenRecorder screenRecorder,
                       LogCapture logCapture,
                       ExecutionStateTracker stateTracker,
                       VisualStateHolder visualState,
                       RunObserver runObserver,
                       OperatorPrompts operatorPrompts,
                       ExecutionRunService executionRunService) {
        this.knowledgeBasedExecutionOrchestrator = knowledgeBasedExecutionOrchestrator;
        this.knowledgeService = knowledgeService;
        this.uiTestAgentConfig = uiTestAgentConfig;
        this.context = context;
        this.screenRecorder = screenRecorder;
        this.logCapture = logCapture;
        this.stateTracker = stateTracker;
        this.visualState = visualState;
        this.runObserver = runObserver;
        this.operatorPrompts = operatorPrompts;
        this.executionRunService = executionRunService;
    }

    public TestExecutionResult executeTestCase(TestCase testCase) {
        var testExecutionStartTimestamp = now();
        SystemInfo systemInfo = null;
        try {
            LOG.info("Starting execution of the test case '{}'", testCase.name());
            // Seeded before the first executed item so that the data table is available even when the operator starts
            // the run from a later step.
            context.seedFromDataTable(testCase.testData());
            // After seeding, so that the secrets of the data table are registered before the panel shows the test case
            runObserver.taskStarted(testCase);
            systemInfo = getSystemInfo();
            screenRecorder.beginScreenCapture();
            logCapture.start();

            executionRunService.start(testCase.name());
            try {
                var result = executeFromStartingStep(testCase, testExecutionStartTimestamp, systemInfo);
                executionRunService.finish(runStatusOf(result.testExecutionStatus()));
                return result;
            } catch (RuntimeException e) {
                executionRunService.finish(runStatusOf(ERROR));
                throw e;
            } finally {
                LOG.info("Finished execution of the test case '{}'", testCase.name());
                logCapture.stop();
            }
        } catch (Exception e) {
            // A cancelled run still answers with its ERROR result, which the executor drops and the panel shows as aborted.
            if (isCancellation(e)) {
                LOG.info("The execution of the test case was cancelled: {}", e.getMessage());
            } else {
                LOG.error("Unexpected error during test case execution", e);
            }
            // Whatever was captured before the failure is what makes the failure diagnosable, so the logs and the
            // recording are reported here exactly as they are on every other exit path. Both are empty/null when the
            // failure happened before capturing started.
            return resultOf(testCase.name(), ERROR, "Unexpected error during test case execution: %s".formatted(e.getMessage()),
                    captureScreen(), systemInfo == null ? getSystemInfo() : systemInfo, testExecutionStartTimestamp);
        }
    }

    private TestExecutionResult executeFromStartingStep(TestCase testCase, Instant testExecutionStartTimestamp, SystemInfo systemInfo) {
        int startingStepIndex = 0;
        if (!uiTestAgentConfig.isFullyUnattended()) {
            startingStepIndex = operatorPrompts.selectStartingStep(testCase.testSteps());
            if (startingStepIndex < 0) {
                LOG.info("Operator selected to abort execution from the step selection dialog.");
                return resultOf(testCase.name(), ERROR, "Execution was cancelled by the operator in the step selection dialog.",
                        captureScreen(), systemInfo, testExecutionStartTimestamp);
            } else if (startingStepIndex > 0) {
                LOG.info("Operator selected to start from step #{} (0-indexed)", startingStepIndex);
            }
        }
        return executeWithKnowledgeFlow(testCase, startingStepIndex, testExecutionStartTimestamp, systemInfo);
    }

    // A cancelled run still returns a result, after the interrupt that cancelled it
    private static ExecutionRun.Status runStatusOf(TestExecutionStatus status) {
        if (Thread.currentThread().isInterrupted()) {
            return ExecutionRun.Status.ABORTED;
        }
        return switch (status) {
            case PASSED -> ExecutionRun.Status.PASSED;
            case FAILED -> ExecutionRun.Status.FAILED;
            case ERROR -> ExecutionRun.Status.ERROR;
        };
    }

    private TestExecutionResult executeWithKnowledgeFlow(TestCase testCase, int startingStepIndex, Instant testExecutionStartTimestamp,
                                                         SystemInfo systemInfo) {
        try {
            knowledgeBasedExecutionOrchestrator.executeBasedOnKnowledge(context, testCase, startingStepIndex, stateTracker);
            var outcome = context.outcome();
            if (outcome.status() != PASSED) {
                LOG.error("The test case '{}' ended with {}: {}", testCase.name(), outcome.status(), outcome.errorMessage());
            }
            return resultOf(testCase.name(), outcome.status(), outcome.errorMessage(), screenshotOf(outcome.status()), systemInfo,
                    testExecutionStartTimestamp);
        } catch (Exception e) {
            rethrowIfCancelled("The knowledge-based execution of test case '%s'".formatted(testCase.name()), e);
            LOG.error("Error during knowledge-based execution", e);
            return resultOf(testCase.name(), ERROR, "Knowledge-based execution error: %s".formatted(e.getMessage()), captureScreen(),
                    systemInfo, testExecutionStartTimestamp);
        } finally {
            knowledgeService.onSessionEnd();
        }
    }

    // A failed verification carries the screenshot of its step; a failed precondition shows the screen it was checked on.
    private @Nullable BufferedImage screenshotOf(TestExecutionStatus status) {
        if (status != ERROR) {
            return null;
        }
        return context.hasPreconditionFailures() ? visualState.get().screenshot() : captureScreen();
    }

    private TestExecutionResult resultOf(String testCaseName, TestExecutionStatus status, @Nullable String errorMessage,
                                         @Nullable BufferedImage screenshot, SystemInfo systemInfo, Instant testExecutionStartTimestamp) {
        return new TestExecutionResult(testCaseName, status, context.getPreconditionExecutionHistory(), context.getTestStepExecutionHistory(),
                testExecutionStartTimestamp, now(), errorMessage, systemInfo, logCapture.getLogs(), screenshot,
                screenRecorder.getCurrentRecordingPath());
    }

    private SystemInfo getSystemInfo() {
        var device = DEFAULT_DEVICE;
        try {
            device = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            LOG.debug("The host name is unknown, so the device is reported as '{}': {}", DEFAULT_DEVICE, e.getMessage());
        }
        var os = "%s %s".formatted(System.getProperty("os.name"), System.getProperty("os.version"));
        return new SystemInfo(device, os, uiTestAgentConfig.getTestBrowser(), uiTestAgentConfig.getTestEnvironment());
    }
}
