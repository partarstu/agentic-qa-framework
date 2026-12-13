// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.reporting;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.AgentInfo;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.orchestrator.reporting.AllureReport.ReportGenerationException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.ZoneOffset.UTC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;

class AllureReportTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-16T12:00:00Z");
    private static final String STRUCTURED_LINE = """
            {"timestamp": "2026-05-04T10:33:56+00:00", "level": "ERROR", "message": "Click failed", "logger": "ui"}""";

    @TempDir
    Path root;
    private final Process process = mock(Process.class);
    private final List<List<String>> commands = new ArrayList<>();

    @BeforeEach
    void succeedingCommandLine() throws InterruptedException {
        stubProcess(0, "", "");
    }

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    @Test
    void generate_shouldWriteOneResultPerRun_withItsNameStatusStepsTimesAndFiles() throws IOException {
        var steps = List.of(new StepRun("Open the page", List.of(), "Shown", "Shown", SUCCESS, "", Instant.parse("2023-01-01T10:00:10Z"), null),
                new StepRun("Submit", List.of(), "Welcome", "Error page", FAILURE, "Refused", null, Instant.parse("2023-01-01T10:00:30Z")));
        var files = List.of(new FileArtifact("screen", "MTIz".getBytes(UTF_8), "image/png"), new FileArtifact("empty.txt", new byte[0],
                "text/plain"), new FileArtifact("dump", new byte[]{1, 2}, ""));

        report("/opt/allure").generateReport(List.of(run(PASSED, steps, files)));

        var result = onlyResult();
        assertThat(result.get("name").textValue()).isEqualTo("TC1");
        assertThat(result.get("status").textValue()).isEqualTo("passed");
        assertThat(result.has("statusDetails")).isFalse();
        assertThat(result.get("start").longValue()).isEqualTo(Instant.parse("2023-01-01T10:00:00Z").toEpochMilli());
        assertThat(result.get("stop").longValue()).isEqualTo(Instant.parse("2023-01-01T10:01:00Z").toEpochMilli());
        var firstStep = result.get("steps").get(0);
        assertThat(firstStep.get("name").textValue()).isEqualTo("Open the page");
        assertThat(firstStep.get("status").textValue()).isEqualTo("passed");
        assertThat(firstStep.get("statusDetails").get("message").textValue()).isEqualTo("Shown");
        assertThat(firstStep.get("start").longValue()).isEqualTo(Instant.parse("2023-01-01T10:00:10Z").toEpochMilli());
        assertThat(firstStep.has("stop")).isFalse();
        var secondStep = result.get("steps").get(1);
        assertThat(secondStep.get("status").textValue()).isEqualTo("failed");
        assertThat(secondStep.get("statusDetails").get("message").textValue()).isEqualTo("Refused");
        assertThat(secondStep.has("start")).isFalse();
        assertThat(secondStep.get("stop").longValue()).isEqualTo(Instant.parse("2023-01-01T10:00:30Z").toEpochMilli());
        var attachments = result.get("attachments");
        assertThat(attachments).hasSize(2);
        assertThat(attachments.get(0).get("name").textValue()).isEqualTo("screen");
        assertThat(attachments.get(0).get("type").textValue()).isEqualTo("image/png");
        assertThat(attachments.get(0).get("source").textValue()).endsWith("-attachment.png");
        assertThat(resultsDirectory().resolve(attachments.get(0).get("source").textValue())).hasBinaryContent("MTIz".getBytes(UTF_8));
        assertThat(attachments.get(1).get("source").textValue()).endsWith("-attachment.bin");
        assertThat(resultsDirectory().resolve(attachments.get(1).get("source").textValue())).hasBinaryContent(new byte[]{1, 2});
    }

    @Test
    void generate_shouldWriteAFailedRunWithItsErrorAndItsLogAsTrace() throws IOException {
        var logs = new FileArtifact("execution_logs_login.log", "Error logs".getBytes(UTF_8), "text/plain");

        report(null).generateReport(List.of(run(FAILED, List.of(), List.of(logs))));

        var result = onlyResult();
        assertThat(result.get("status").textValue()).isEqualTo("failed");
        assertThat(result.get("statusDetails").get("message").textValue()).isEqualTo("Failure msg");
        assertThat(result.get("statusDetails").get("trace").textValue()).isEqualTo("Error logs");
    }

    @Test
    void readableTrace_shouldRenderTheStructuredLinesOfEveryLogFile_joinedByABlankLine() throws IOException {
        var first = new FileArtifact("execution_logs_login.log", "%s\nplain line".formatted(STRUCTURED_LINE).getBytes(UTF_8), "text/plain");
        var second = new FileArtifact("agent_logs.txt", "second file\n".getBytes(UTF_8), "text/plain");
        var screenshot = new FileArtifact("screen.png", new byte[]{1}, "image/png");

        report(null).generateReport(List.of(run(ERROR, List.of(), List.of(first, screenshot, second))));

        var result = onlyResult();
        assertThat(result.get("status").textValue()).isEqualTo("broken");
        assertThat(result.get("statusDetails").get("trace").textValue())
                .isEqualTo("2026-05-04T10:33:56+00:00 - ui - ERROR - Click failed\nplain line\n\nsecond file");
    }

    @Test
    void generate_shouldWriteAFailureWithoutTrace_whenTheRunHasNoLogFile() throws IOException {
        report(null).generateReport(List.of(run(ERROR, List.of(), List.of())));

        var details = onlyResult().get("statusDetails");
        assertThat(details.get("message").textValue()).isEqualTo("Failure msg");
        assertThat(details.has("trace")).isFalse();
    }

    @Test
    void stepTimes_shouldBeTheirMilliseconds_andLeftOutWhenAbsent() throws IOException {
        var step = new StepRun("Step 1", List.of(), "", "OK", SUCCESS, "", Instant.parse("2026-05-04T10:33:56.442422967Z"), null);

        report(null).generateReport(List.of(run(PASSED, List.of(step), List.of())));

        var writtenStep = onlyResult().get("steps").get(0);
        assertThat(writtenStep.get("start").longValue()).isEqualTo(Instant.parse("2026-05-04T10:33:56.442Z").toEpochMilli());
        assertThat(writtenStep.has("stop")).isFalse();
    }

    @Test
    void runTimes_shouldBeTheCurrentTime_whenTheRunHasNone() throws IOException {
        var run = new TestCaseRun(List.of(), "TEST-1", "TC1", PASSED, "", List.of(), null, null, null, null, null, null, List.of());

        report(null).generateReport(List.of(run));

        var result = onlyResult();
        assertThat(result.get("start").longValue()).isEqualTo(NOW.toEpochMilli());
        assertThat(result.get("stop").longValue()).isEqualTo(NOW.toEpochMilli());
    }

    @Test
    void tags_shouldBeTheAgentsNameVersionAndEnvironment_eachFilterableOnItsOwn() throws IOException {
        var run = new TestCaseRun(List.of(), "TEST-1", "TC1", PASSED, "", List.of(), Instant.parse("2023-01-01T10:00:00Z"), Instant.parse("2023-01-01T10:01:00Z"), null,
                null, null, new AgentInfo("Agent 1", "2.5", "Staging"), List.of());

        report(null).generateReport(List.of(run));

        assertThat(onlyResult().get("labels"))
                .extracting(label -> "%s=%s".formatted(label.get("name").textValue(), label.get("value").textValue()))
                .containsExactly("tag=Agent 1", "tag=2.5", "tag=Staging");
    }

    @Test
    void tags_shouldBeNone_withoutAgentInfo() throws IOException {
        report(null).generateReport(List.of(run(PASSED, List.of(), List.of())));

        assertThat(onlyResult().get("labels")).isEmpty();
    }

    @Test
    void generate_shouldEmptyTheResultsAndReportDirectoriesFirst_keepingThem() throws IOException {
        Files.createDirectories(resultsDirectory().resolve("old"));
        Files.writeString(resultsDirectory().resolve("old").resolve("dummy.md"), "old");
        Files.writeString(resultsDirectory().resolve("old-result.json"), "{}");
        Files.createDirectories(root.resolve("allure-report"));
        Files.writeString(root.resolve("allure-report").resolve("dummy.html"), "old");

        report(null).generateReport(List.of());

        try (var results = Files.list(resultsDirectory()); var report = Files.list(root.resolve("allure-report"))) {
            assertThat(results).isEmpty();
            assertThat(report).isEmpty();
        }
    }

    @Test
    void generate_shouldFail_whenTheReportsRootDoesNotExist() {
        var missing = root.resolve("missing");

        assertThatThrownBy(() -> new AllureReport(missing, null, _ -> process, Clock.fixed(NOW, UTC)).generateReport(List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("The provided path does not exist: %s".formatted(missing));
        assertThat(commands).isEmpty();
    }

    @Test
    void generateCommand_shouldRunTheAllureOfItsHome_onTheResults() {
        report("/opt/allure-2.34.1").generateReport(List.of());

        assertThat(commands).containsExactly(List.of(Path.of("/opt/allure-2.34.1", "bin", "allure").toString(), "-v", "generate", "-o",
                root.resolve("allure-report").toAbsolutePath().toString(), "--clean", "--single-file", resultsDirectory().toString()));
    }

    @Test
    void generateCommand_shouldRunTheAllureOnThePath_withAWarning_whenNoHomeIsSet() {
        var messages = loggedMessagesOf(AllureReport.class, () -> report(null).generateReport(List.of()));

        assertThat(commands).singleElement().satisfies(command -> assertThat(command.getFirst()).isEqualTo("allure"));
        assertThat(messages).contains("ALLURE_HOME environment variable not set. Assuming 'allure' is in the system's PATH.",
                "Allure report generated successfully.");
    }

    @Test
    void generateFailure_shouldFailWithTheExitStatus_loggingTheCommandsOutput() throws InterruptedException {
        stubProcess(1, "partial output", "invalid results");

        var messages = loggedMessagesOf(AllureReport.class, () -> assertThatThrownBy(() -> report(null).generateReport(List.of()))
                .isInstanceOf(ReportGenerationException.class)
                .hasMessage("Command %s returned non-zero exit status 1.".formatted(commands.getFirst())));

        assertThat(messages).contains("Failed to generate Allure report.", "Stdout: partial output", "Stderr: invalid results")
                .doesNotContain("Allure report generated successfully.");
    }

    @Test
    void generateMissingCommand_shouldFailNamingTheCommand() {
        var report = new AllureReport(root, null, _ -> {
            throw new IOException("Cannot run program \"allure\": error=2, No such file or directory");
        }, Clock.fixed(NOW, UTC));

        var messages = loggedMessagesOf(AllureReport.class, () -> assertThatThrownBy(() -> report.generateReport(List.of()))
                .isInstanceOf(ReportGenerationException.class).hasCauseInstanceOf(IOException.class)
                .hasMessage("""
                        The Allure command line 'allure' could not be started: Cannot run program "allure": error=2, No such file \
                        or directory"""));

        assertThat(messages).contains("""
                Allure command not found. Please ensure Allure is installed and ALLURE_HOME is set, or that 'allure' is in your PATH.""");
    }

    @Test
    void generateInterrupted_shouldStopTheCommandAndCancel_keepingTheInterruptFlag() throws InterruptedException {
        when(process.waitFor()).thenThrow(new InterruptedException("stopped"));

        var messages = loggedMessagesOf(AllureReport.class, () -> assertThatThrownBy(() -> report(null).generateReport(List.of()))
                .isInstanceOf(CancellationException.class).hasCauseInstanceOf(InterruptedException.class));

        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        verify(process).destroyForcibly();
        assertThat(messages).noneMatch(message -> message.startsWith("Failed"));
    }

    @Test
    void generateError_shouldPassAnErrorOfTheOutputReaderUnchanged() {
        when(process.getInputStream()).thenThrow(new OutOfMemoryError("no memory for the output"));

        assertThatThrownBy(() -> report(null).generateReport(List.of())).isInstanceOf(OutOfMemoryError.class)
                .hasMessage("no memory for the output");
    }

    @Test
    void generateReadFailure_shouldFail_whenTheCommandsOutputCannotBeRead() {
        when(process.getErrorStream()).thenThrow(new UncheckedIOException(new IOException("closed")));

        assertThatThrownBy(() -> report(null).generateReport(List.of())).isInstanceOf(ReportGenerationException.class)
                .hasMessage("Could not read the output of the Allure command line");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void attachments_shouldFail_whenAMediaTypeWouldPlaceTheFileOutsideTheResults() {
        var file = new FileArtifact("screen", new byte[]{1}, "image/x\\..\\..\\evil");

        assertThatThrownBy(() -> report(null).generateReport(List.of(run(PASSED, List.of(), List.of(file)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The media type 'image/x\\..\\..\\evil' of the file 'screen' is no file extension");
    }

    private AllureReport report(String allureHome) {
        return new AllureReport(root, allureHome, command -> {
            commands.add(command);
            return process;
        }, Clock.fixed(NOW, UTC));
    }

    private void stubProcess(int exitCode, String standardOutput, String standardError) throws InterruptedException {
        when(process.getInputStream()).thenReturn(new ByteArrayInputStream(standardOutput.getBytes(UTF_8)));
        when(process.getErrorStream()).thenReturn(new ByteArrayInputStream(standardError.getBytes(UTF_8)));
        when(process.waitFor()).thenReturn(exitCode);
    }

    private Path resultsDirectory() {
        return root.resolve("allure-results").toAbsolutePath();
    }

    private JsonNode onlyResult() throws IOException {
        try (var files = Files.list(resultsDirectory())) {
            var results = files.filter(file -> file.getFileName().toString().endsWith("-result.json")).toList();
            assertThat(results).hasSize(1);
            return JSON.readTree(results.getFirst().toFile());
        }
    }

    private static TestCaseRun run(TestExecutionStatus status, List<StepRun> steps, List<FileArtifact> files) {
        return new TestCaseRun(steps, "TEST-1", "TC1", status, "Failure msg", files, Instant.parse("2023-01-01T10:00:00Z"), Instant.parse("2023-01-01T10:01:00Z"), null,
                null, null, null, List.of());
    }
}
