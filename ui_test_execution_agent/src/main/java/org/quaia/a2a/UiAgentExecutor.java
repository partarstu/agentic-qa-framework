// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Part;
import jakarta.inject.Singleton;
import org.quaia.UiAgentRequestScopeFactory;
import org.quaia.UiTestAgent;
import org.quaia.UiTestAgentConfig;
import org.quaia.core.a2a.AbstractAgentExecutor;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.model.VisualStateHolder.VisualState;
import org.quaia.panel.RunObserver;

import java.awt.image.BufferedImage;
import java.util.List;

import static org.quaia.core.utils.ImageUtils.convertImageToBase64;
import static org.quaia.utils.UiCommonUtils.captureScreen;

@Singleton
public class UiAgentExecutor extends AbstractAgentExecutor {
    public static final String SCREENSHOT_FORMAT = "png";
    private final UiAgentRequestScopeFactory requestScopeFactory;
    private final RunObserver runObserver;

    public UiAgentExecutor(UiAgentRequestScopeFactory requestScopeFactory, RunObserver runObserver, BudgetManager budgetManager,
                           GenAiMetrics metrics, AgentCard agentCard, UiTestAgentConfig config) {
        super(budgetManager, metrics, agentCard.name(), config);
        this.requestScopeFactory = requestScopeFactory;
        this.runObserver = runObserver;
    }

    @Override
    protected @NotNull TestExecutionResult executeTestCase(@NotNull TestCase testCase, @NotNull StreamingEventEmitter eventEmitter) {
        var observedEmitter = runObserver.observe(eventEmitter);
        TestExecutionResult result = null;
        try (var requestScope = requestScopeFactory.create(new VisualState(captureScreen()), observedEmitter)) {
            result = requestScope.get(UiTestAgent.class).executeTestCase(testCase);
            return result;
        } finally {
            // A cancel interrupts the run, which then still returns an ERROR result; the panel shows it aborted, as A2A does
            if (result == null || isCancelled()) {
                runObserver.taskAborted();
            } else {
                runObserver.taskFinished(result);
            }
        }
    }

    @Override
    protected List<Part<?>> buildStepArtifactParts(TestStepResult stepResult) {
        if (stepResult.screenshot() != null) {
            String fileName = "screenshot_for_the_test_step_%s.%s".formatted(
                    stepResult.testStep().stepDescription().replaceAll("\\s", "_").toLowerCase(), SCREENSHOT_FORMAT);
            return List.of(buildScreenshotPart(stepResult.screenshot(), fileName));
        }
        return List.of();
    }

    @Override
    protected List<Part<?>> buildFinalArtifactParts(TestExecutionResult result) {
        // Per-step screenshots are already streamed with their step result artifacts and accumulated into the task, so
        // the final artifact only adds the end-of-test general screenshot to avoid transferring every screenshot twice.
        if (result.screenshot() != null) {
            String fileName = "general_screenshot_for_the_test_case_%s.%s".formatted(
                    result.testCaseName().replaceAll("\\s", "_").toLowerCase(), SCREENSHOT_FORMAT);
            return List.of(buildScreenshotPart(result.screenshot(), fileName));
        }
        return List.of();
    }

    private static Part<?> buildScreenshotPart(BufferedImage screenshot, String fileName) {
        return new FilePart(new FileWithBytes(
                "image/" + SCREENSHOT_FORMAT, fileName, convertImageToBase64(screenshot, SCREENSHOT_FORMAT)));
    }
}
