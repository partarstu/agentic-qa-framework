// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import dev.langchain4j.model.output.structured.Description;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.TestCase.TestStep;

import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.List;

import static java.util.Objects.requireNonNullElse;

/**
 * The result of a test case an execution agent ran, with the screenshot and the recording of an agent that takes them.
 *
 * @param logs the captured log lines, which the executor sends as a file of their own
 */
public record TestExecutionResult(@NotNull String testCaseName,
                                  @NotNull TestExecutionStatus testExecutionStatus,
                                  @NotNull List<PreconditionResult> preconditionResults,
                                  @NotNull List<TestStepResult> stepResults,
                                  @Nullable Instant executionStartTimestamp,
                                  @Nullable Instant executionEndTimestamp,
                                  @Nullable String generalErrorMessage,
                                  @Nullable SystemInfo systemInfo,
                                  @NotNull List<String> logs,
                                  @Nullable BufferedImage screenshot,
                                  @Nullable String videoPath) {

    public TestExecutionResult {
        preconditionResults = List.copyOf(preconditionResults);
        stepResults = List.copyOf(stepResults);
        logs = List.copyOf(requireNonNullElse(logs, List.of()));
    }

    /** The result of an agent that takes no screenshot and records no video. */
    public TestExecutionResult(@NotNull String testCaseName, @NotNull TestExecutionStatus testExecutionStatus,
                               @NotNull List<PreconditionResult> preconditionResults, @NotNull List<TestStepResult> stepResults,
                               @Nullable Instant executionStartTimestamp, @Nullable Instant executionEndTimestamp,
                               @Nullable String generalErrorMessage, @Nullable SystemInfo systemInfo, @Nullable List<String> logs) {
        this(testCaseName, testExecutionStatus, preconditionResults, stepResults, executionStartTimestamp, executionEndTimestamp,
                generalErrorMessage, systemInfo, logs, null, null);
    }

    @Override
    public @NotNull String toString() {
        var text = new StringBuilder();
        text.append("============================================================\n");
        text.append("Test Case: ").append(testCaseName).append("\n");
        text.append("Execution Result: ").append(testExecutionStatus).append("\n");
        if (generalErrorMessage != null && !generalErrorMessage.isBlank()) {
            text.append("Error Message: ").append(generalErrorMessage).append("\n");
        }
        text.append("Start Time: ").append(orNotAvailable(executionStartTimestamp)).append("\n");
        text.append("End Time: ").append(orNotAvailable(executionEndTimestamp)).append("\n");
        if (systemInfo != null) {
            text.append("System Info: ").append(systemInfo).append("\n");
        }
        text.append("============================================================\n");
        if (!preconditionResults.isEmpty()) {
            text.append("Preconditions:\n");
            for (int i = 0; i < preconditionResults.size(); i++) {
                var result = preconditionResults.get(i);
                text.append("\n[Precondition ").append(i + 1).append("]\n");
                text.append("  - Description: ").append(result.precondition()).append("\n");
                text.append("  - Status: ").append(result.success() ? "SUCCESS" : "FAILURE").append("\n");
                if (!result.success() && result.errorMessage() != null) {
                    text.append("  - Error: ").append(result.errorMessage()).append("\n");
                }
            }
            text.append("------------------------------------------------------------\n");
        }
        text.append("Steps:\n");
        if (stepResults.isEmpty()) {
            text.append("  - No steps were executed.\n");
        }
        for (int i = 0; i < stepResults.size(); i++) {
            text.append("\n[Step ").append(i + 1).append("]\n");
            text.append("  ").append(stepResults.get(i).toString().replace("\n", "\n  ")).append("\n");
        }
        text.append("====================== End of Test =======================");
        return text.toString();
    }

    private static String orNotAvailable(@Nullable Instant time) {
        return time == null ? "N/A" : time.toString();
    }

    public enum TestExecutionStatus {
        PASSED, FAILED, ERROR
    }

    @Description("Description of the system on which the agent executed the test case")
    public record SystemInfo(
            @Description("Device name or type (e.g., iPhone 14, Windows 11 PC)") String device,
            @Description("Operating System version") String osVersion,
            @Description("Browser name and version (if applicable)") String browser,
            @Description("Execution environment (e.g., QA Staging, Production, Dev)") String environment) {
    }

    /** The result of one executed test step, with the screenshot of an agent that takes one. */
    public record TestStepResult(@NotNull TestStep testStep,
                                 @NotNull TestStepResultStatus executionStatus,
                                 @Nullable String errorMessage,
                                 @Nullable String actualResult,
                                 @Nullable BufferedImage screenshot,
                                 @Nullable Instant executionStartTimestamp,
                                 @Nullable Instant executionEndTimestamp) {

        /** The result of a step of an agent that takes no screenshot. */
        public TestStepResult(@NotNull TestStep testStep, @NotNull TestStepResultStatus executionStatus, @Nullable String errorMessage,
                              @Nullable String actualResult, @Nullable Instant executionStartTimestamp,
                              @Nullable Instant executionEndTimestamp) {
            this(testStep, executionStatus, errorMessage, actualResult, null, executionStartTimestamp, executionEndTimestamp);
        }

        @Override
        public @NotNull String toString() {
            var text = new StringBuilder();
            text.append("TestStepResult:\n");
            text.append("  - Step: ").append(testStep).append("\n");
            text.append("  - Status: ").append(executionStatus).append("\n");
            if (executionStatus != TestStepResultStatus.SUCCESS && errorMessage != null && !errorMessage.isBlank()) {
                text.append("  - Error: ").append(errorMessage).append("\n");
            }
            if (screenshot != null) {
                text.append("  - Screenshot: Available\n");
            }
            text.append("  - Start Time: ").append(orNotAvailable(executionStartTimestamp)).append("\n");
            text.append("  - End Time: ").append(orNotAvailable(executionEndTimestamp));
            return text.toString();
        }

        public enum TestStepResultStatus {
            SUCCESS, FAILURE, ERROR
        }
    }

    /** The result of one executed precondition, with the screenshot of an agent that takes one. */
    public record PreconditionResult(@NotNull String precondition,
                                     boolean success,
                                     @Nullable String errorMessage,
                                     @Nullable BufferedImage screenshot,
                                     @Nullable Instant executionStartTimestamp,
                                     @Nullable Instant executionEndTimestamp) {

        /** The result of a precondition of an agent that takes no screenshot. */
        public PreconditionResult(@NotNull String precondition, boolean success, @Nullable String errorMessage,
                                  @Nullable Instant executionStartTimestamp, @Nullable Instant executionEndTimestamp) {
            this(precondition, success, errorMessage, null, executionStartTimestamp, executionEndTimestamp);
        }
    }
}
