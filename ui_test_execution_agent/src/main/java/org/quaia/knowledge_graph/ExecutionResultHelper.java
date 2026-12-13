// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.utils.CommonUtils;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;

import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static java.time.Instant.now;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;
import static org.quaia.core.utils.CommonUtils.isBlank;
import static org.quaia.core.utils.CommonUtils.isNotBlank;
import static org.quaia.utils.UiCommonUtils.captureScreen;

final class ExecutionResultHelper {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionResultHelper.class);

    private ExecutionResultHelper() {
    }

    static PreconditionResult failedPreconditionResult(String description, String errorMessage) {
        return new PreconditionResult(description, false, errorMessage, captureScreen(), now(), now());
    }

    static TestStepResult unsuccessfulStepResult(TestStep testStep, TestStepResultStatus status, String errorMessage) {
        return new TestStepResult(testStep, status, errorMessage, null, captureScreen(), now(), now());
    }

    static TestStepResult mergeAtomicResults(TestStep testStep, List<TestStepResult> results) {
        if (results.isEmpty()) {
            var errorMessage = "Execution of test step '%s' was aborted.".formatted(testStep.stepDescription());
            LOG.error(errorMessage);
            // An abort is not a failed verification, so it surfaces as ERROR per the unified status contract.
            return new TestStepResult(testStep, ERROR, errorMessage, "No atomic steps executed", null, now(), now());
        }

        boolean allSuccess = results.stream().allMatch(r -> r.executionStatus() == SUCCESS);
        var finalError = results.stream()
                .map(TestStepResult::errorMessage)
                .filter(CommonUtils::isNotBlank)
                .collect(joining("\n"))
                .trim();
        if (isBlank(finalError) && !allSuccess) {
            finalError = "Execution of test step '%s' was aborted.".formatted(testStep.stepDescription());
        }
        if (allSuccess && isNotBlank(finalError)) {
            LOG.error("Got a situation when procedure results are OK, but one of them has error message. It means there's a bug in the " +
                    "corresponding code. The steps affected:\n <{}>", results);
        }
        // ERROR must survive the merge: FAILURE is reserved for failed verifications, while any executor error makes
        // the whole step (and thus the test case) an ERROR.
        boolean anyError = results.stream().anyMatch(r -> r.executionStatus() == ERROR);
        var finalStatus = isBlank(finalError) ? SUCCESS : anyError ? ERROR : FAILURE;
        var finalActualResult = results.stream()
                .map(TestStepResult::actualResult)
                .filter(Objects::nonNull)
                .filter(r -> !r.equals(StepExecutionOrchestrator.NO_VERIFICATION_REQUIRED))
                .collect(joining("\n"));
        Instant start = results.getFirst().executionStartTimestamp();
        Instant end = results.getLast().executionEndTimestamp();
        BufferedImage screenshot = results.getLast().screenshot();
        return new TestStepResult(testStep, finalStatus, finalError, finalActualResult, screenshot, start, end);
    }

    static PreconditionResult mergePreconditionResults(String preconditionDescription, List<PreconditionResult> results) {
        if (results.isEmpty()) {
            var errorMessage = "Execution of precondition '%s' was aborted.".formatted(preconditionDescription);
            LOG.error(errorMessage);
            return new PreconditionResult(preconditionDescription, false, errorMessage, captureScreen(), now(), now());
        }
        var start = results.getFirst().executionStartTimestamp();
        var end = results.getLast().executionEndTimestamp();
        var failedResult = results.stream().filter(r -> !r.success()).findFirst();
        return failedResult.map(r ->
                        new PreconditionResult(preconditionDescription, false, r.errorMessage(), r.screenshot(), start, end))
                .orElseGet(() -> new PreconditionResult(preconditionDescription, true, null, null, start, end));
    }
}
