// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.SystemInfo;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;

/**
 * The result of an executed test case as an execution agent reports it, completed by the orchestrator with the files, the incident, the
 * test case, the data table row it ran with and the agent.
 *
 * @param dataRow the row of the test case's data table the run used, empty for a test case without one
 */
public record TestCaseRun(@NotNull List<StepRun> stepResults,
                          @NotNull String testCaseKey,
                          @NotNull String testCaseName,
                          @NotNull TestExecutionStatus testExecutionStatus,
                          @NotNull String generalErrorMessage,
                          @NotNull List<FileArtifact> artifacts,
                          @Nullable Instant startTimestamp,
                          @Nullable Instant endTimestamp,
                          @Nullable String systemDescription,
                          @Nullable IncidentCreationResult incidentCreationResult,
                          @Nullable StoredTestCase testCase,
                          @Nullable AgentInfo agentInfo,
                          @NotNull List<DataEntry> dataRow) {
    private static final Logger LOG = LoggerFactory.getLogger(TestCaseRun.class);
    private static final String SYSTEM_PART_SEPARATOR = ", ";

    public TestCaseRun {
        stepResults = List.copyOf(requireNonNull(stepResults, "stepResults is required"));
        requireNonNull(testCaseKey, "testCaseKey is required");
        requireNonNull(testCaseName, "testCaseName is required");
        requireNonNull(testExecutionStatus, "testExecutionStatus is required");
        requireNonNull(generalErrorMessage, "generalErrorMessage is required");
        artifacts = List.copyOf(requireNonNullElse(artifacts, List.of()));
        dataRow = List.copyOf(requireNonNullElse(dataRow, List.of()));
    }

    /**
     * The run an execution agent reports: its own result without a key, files, incident, test case, row or agent, which the orchestrator
     * adds; a failed precondition makes it an {@code ERROR} with the precondition's message as the general error.
     */
    public static @NotNull TestCaseRun of(@NotNull TestExecutionResult result) {
        var failedPrecondition = result.preconditionResults().stream().filter(precondition -> !precondition.success()).findFirst();
        var status = failedPrecondition.isPresent() ? ERROR : result.testExecutionStatus();
        var generalError = failedPrecondition.map(PreconditionResult::errorMessage).orElse(result.generalErrorMessage());
        var steps = result.stepResults().stream().map(StepRun::of).toList();
        return new TestCaseRun(steps, "", result.testCaseName(), status, requireNonNullElse(generalError, ""), List.of(),
                result.executionStartTimestamp(), result.executionEndTimestamp(), descriptionOf(result.systemInfo()), null, null, null,
                List.of());
    }

    private static @Nullable String descriptionOf(@Nullable SystemInfo systemInfo) {
        if (systemInfo == null) {
            return null;
        }
        var parts = Stream.of(labelled("Device", systemInfo.device()), labelled("OS", systemInfo.osVersion()),
                        labelled("Browser", systemInfo.browser()), labelled("Environment", systemInfo.environment()))
                .flatMap(Optional::stream)
                .toList();
        return parts.isEmpty() ? null : String.join(SYSTEM_PART_SEPARATOR, parts);
    }

    private static Optional<String> labelled(String label, @Nullable String value) {
        return value == null || value.isBlank() ? Optional.empty() : Optional.of("%s: %s".formatted(label, value));
    }

    public @NotNull TestCaseRun withIncidentCreationResult(@Nullable IncidentCreationResult incidentCreationResult) {
        return new TestCaseRun(stepResults, testCaseKey, testCaseName, testExecutionStatus, generalErrorMessage, artifacts, startTimestamp,
                endTimestamp, systemDescription, incidentCreationResult, testCase, agentInfo, dataRow);
    }

    /** Traceability data about the agent that produced a test execution result. */
    public record AgentInfo(@NotNull String agentName, @NotNull String agentVersion, @NotNull String environment) {
    }

    /** The result of one executed test step: absent texts empty. */
    public record StepRun(@NotNull String stepDescription,
                          @NotNull List<String> testData,
                          @NotNull String expectedResults,
                          @NotNull String actualResults,
                          @NotNull TestStepResultStatus executionStatus,
                          @NotNull String errorMessage,
                          @Nullable Instant executionStartTimestamp,
                          @Nullable Instant executionEndTimestamp) {

        public StepRun {
            requireNonNull(stepDescription, "stepDescription is required");
            testData = List.copyOf(requireNonNullElse(testData, List.of()));
            expectedResults = requireNonNullElse(expectedResults, "");
            actualResults = requireNonNullElse(actualResults, "");
            requireNonNull(executionStatus, "executionStatus is required");
            errorMessage = requireNonNullElse(errorMessage, "");
        }

        public static @NotNull StepRun of(@NotNull TestStepResult result) {
            var step = result.testStep();
            return new StepRun(step.stepDescription(), step.testData(), step.expectedResults(), result.actualResult(),
                    result.executionStatus(), result.errorMessage(), result.executionStartTimestamp(), result.executionEndTimestamp());
        }
    }

    /** The result of one executed precondition, as an execution agent streams it. */
    public record PreconditionRun(@NotNull String precondition,
                                  boolean success,
                                  @NotNull String errorMessage,
                                  @Nullable Instant executionStartTimestamp,
                                  @Nullable Instant executionEndTimestamp) {

        public static @NotNull PreconditionRun of(@NotNull PreconditionResult result) {
            return new PreconditionRun(result.precondition(), result.success(), requireNonNullElse(result.errorMessage(), ""),
                    result.executionStartTimestamp(), result.executionEndTimestamp());
        }
    }

    /** A file an agent returned with the result of its task: its name, its bytes and their media type. */
    public record FileArtifact(@NotNull String name, byte @NotNull [] content, @NotNull String mediaType) {

        public FileArtifact {
            content = content.clone();
        }

        @Override
        public byte @NotNull [] content() {
            return content.clone();
        }

        public int size() {
            return content.length;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof FileArtifact artifact && name.equals(artifact.name) && Arrays.equals(content, artifact.content)
                    && mediaType.equals(artifact.mediaType);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, Arrays.hashCode(content), mediaType);
        }

        @Override
        public @NotNull String toString() {
            return "FileArtifact[name=%s, mediaType=%s, size=%d]".formatted(name, mediaType, content.length);
        }
    }

    /** Finds the execution log files among the file artifacts of a task and reads their text. */
    public static final class ExecutionLogFiles {
        private static final String LOG_FILE_NAME_PART = "logs";
        private static final List<String> LOG_FILE_EXTENSIONS = List.of(".txt", ".log", ".md");

        private ExecutionLogFiles() {
        }

        /**
         * The texts of the non-empty artifacts whose name contains {@code logs} in any case and ends with {@code .txt}, {@code .log} or
         * {@code .md}, in their order; one whose bytes are no UTF-8 text is left out with a warning.
         */
        public static @NotNull List<String> of(@NotNull List<FileArtifact> artifacts) {
            var texts = new ArrayList<String>();
            for (var artifact : artifacts) {
                if (isLogFile(artifact)) {
                    textOf(artifact).ifPresent(texts::add);
                }
            }
            return List.copyOf(texts);
        }

        private static boolean isLogFile(@NotNull FileArtifact artifact) {
            var name = artifact.name();
            return artifact.size() > 0 && name.toLowerCase(Locale.ROOT).contains(LOG_FILE_NAME_PART)
                    && LOG_FILE_EXTENSIONS.stream().anyMatch(name::endsWith);
        }

        private static @NotNull Optional<String> textOf(@NotNull FileArtifact artifact) {
            try {
                return Optional.of(UTF_8.newDecoder().decode(ByteBuffer.wrap(artifact.content())).toString());
            } catch (CharacterCodingException e) {
                LOG.warn("Failed to decode logs from artifact '{}': {}", artifact.name(), e.toString());
                return Optional.empty();
            }
        }
    }
}
