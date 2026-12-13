// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun.AgentInfo;
import org.quaia.core.dto.TestCaseRun.ExecutionLogFiles;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.dto.TestCaseRun.PreconditionRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.SystemInfo;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.utils.JsonMappers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;

class TestCaseRunTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant START = Instant.parse("2026-05-04T10:33:00Z");
    private static final Instant END = Instant.parse("2026-05-04T10:34:00Z");
    private static final StepRun STEP = new StepRun("Open the login page", List.of("url"), "Shown", "Shown", SUCCESS, "",
            Instant.parse("2026-05-04T10:33:56Z"), null);

    @Test
    void json_shouldHoldEveryFieldInCamelCase_withTheEnumStatusesAndTheTimesInUtc() throws Exception {
        var testCase = new StoredTestCase("KAN-T1", List.of("automated", "api"), "Login", "Logs in", "", "A user exists",
                List.of(new TestStep("Open", List.of("url", "user"), "Shown")), "KAN-7",
                List.of(List.of(new DataEntry("user", "alice"))));
        var incident = new IncidentCreationResult(null, 10_077L, "KAN-77", List.of(new DuplicateIssue("10042", "KAN-42", "Same")));
        var run = new TestCaseRun(List.of(STEP), "KAN-T1", "Login", FAILED, "Step 2 failed",
                List.of(new FileArtifact("execution_logs.md", "log line".getBytes(UTF_8), "text/markdown")), START, END,
                "Agent: UI (version 1.0)", incident, testCase, new AgentInfo("UI Agent", "2.5", "Staging"),
                List.of(new DataEntry("user", "alice")));

        assertThat(JSON.readTree(JsonMappers.toJson(run))).isEqualTo(JSON.readTree("""
                {"stepResults": [{"stepDescription": "Open the login page", "testData": ["url"], "expectedResults": "Shown",
                                  "actualResults": "Shown", "executionStatus": "SUCCESS", "errorMessage": "",
                                  "executionStartTimestamp": "2026-05-04T10:33:56+00:00", "executionEndTimestamp": null}],
                 "testCaseKey": "KAN-T1", "testCaseName": "Login", "testExecutionStatus": "FAILED",
                 "generalErrorMessage": "Step 2 failed",
                 "artifacts": [{"name": "execution_logs.md", "content": "bG9nIGxpbmU=", "mediaType": "text/markdown"}],
                 "startTimestamp": "2026-05-04T10:33:00+00:00", "endTimestamp": "2026-05-04T10:34:00+00:00",
                 "systemDescription": "Agent: UI (version 1.0)",
                 "incidentCreationResult": {"llmComments": null, "incidentId": 10077, "incidentKey": "KAN-77",
                                            "duplicates": [{"issueId": "10042", "issueKey": "KAN-42", "message": "Same"}]},
                 "testCase": {"key": "KAN-T1", "labels": ["automated", "api"], "name": "Login", "summary": "Logs in", "comment": "",
                              "preconditions": "A user exists",
                              "steps": [{"action": "Open", "expectedResults": "Shown", "testData": ["url", "user"]}],
                              "parentIssueKey": "KAN-7", "dataTable": [[{"key": "user", "value": "alice"}]]},
                 "agentInfo": {"agentName": "UI Agent", "agentVersion": "2.5", "environment": "Staging"},
                 "dataRow": [{"key": "user", "value": "alice"}]}"""));
    }

    @Test
    void json_shouldReadBackTheRunItWrote() {
        var run = new TestCaseRun(List.of(STEP), "KAN-T1", "Login", PASSED, "", List.of(), START, END, null, null, null, null, List.of());

        assertThat(JsonMappers.fromJson(JsonMappers.toJson(run), TestCaseRun.class)).isEqualTo(run);
    }

    @Test
    void json_shouldWriteTheFieldsTheOrchestratorDidNotFillAsNull() throws Exception {
        var run = new TestCaseRun(List.of(), "KAN-T1", "Login", PASSED, "", List.of(), START, END, null, null, null, null, List.of());

        var json = JSON.readTree(JsonMappers.toJson(run));

        assertThat(json.get("artifacts").isEmpty()).isTrue();
        assertThat(List.of("systemDescription", "incidentCreationResult", "testCase", "agentInfo"))
                .allSatisfy(field -> assertThat(json.get(field).isNull()).as(field).isTrue());
    }

    @Test
    void withIncidentCreationResult_shouldReplaceOnlyTheIncident_andKeepEveryOtherField() {
        var testCase = new StoredTestCase("KAN-T1", List.of("automated"), "Login", "Logs in", "", "", List.of(), null, List.of());
        var file = new FileArtifact("screen.png", new byte[]{1, 2}, "image/png");
        var row = List.of(new DataEntry("user", "alice"));
        var run = new TestCaseRun(List.of(STEP), "KAN-T1", "Login", FAILED, "Step 1 failed", List.of(file), START, END, "Chrome",
                new IncidentCreationResult(null, 1L, "KAN-1", List.of()), testCase, new AgentInfo("UI Agent", "2.5", "Staging"), row);
        var incident = new IncidentCreationResult("Filed", 10_077L, "KAN-77", List.of());

        var withIncident = run.withIncidentCreationResult(incident);

        assertThat(withIncident).isEqualTo(new TestCaseRun(List.of(STEP), "KAN-T1", "Login", FAILED, "Step 1 failed", List.of(file),
                START, END, "Chrome", incident, testCase, new AgentInfo("UI Agent", "2.5", "Staging"), row));
        assertThat(run.withIncidentCreationResult(null).incidentCreationResult()).isNull();
    }

    @Test
    void constructor_shouldRequireTheIdentifyingFields_andTakeMissingArtifactsAndRowAsNone() {
        assertThatThrownBy(() -> new TestCaseRun(List.of(), null, "Login", PASSED, "", List.of(), START, END, null, null, null, null,
                List.of())).isInstanceOf(NullPointerException.class).hasMessage("testCaseKey is required");
        assertThatThrownBy(() -> new TestCaseRun(List.of(), "K", "Login", null, "", List.of(), START, END, null, null, null, null,
                List.of())).isInstanceOf(NullPointerException.class).hasMessage("testExecutionStatus is required");
        var run = new TestCaseRun(List.of(), "K", "Login", PASSED, "", null, null, null, null, null, null, null, null);
        assertThat(run.artifacts()).isEmpty();
        assertThat(run.dataRow()).isEmpty();
    }

    @Nested
    class OfAgentResult {
        private static final Instant STEP_START = Instant.parse("2026-11-18T08:05:03.120Z");
        private static final Instant STEP_END = Instant.parse("2026-11-18T08:05:09Z");
        private static final TestStep LOGIN = new TestStep("Log in", List.of("user"), "The dashboard is shown");

        private static TestExecutionResult result(TestExecutionStatus status, List<PreconditionResult> preconditions,
                                                  List<TestStepResult> steps, @Nullable String generalError,
                                                  @Nullable SystemInfo systemInfo) {
            return new TestExecutionResult("Login", status, preconditions, steps, STEP_START, STEP_END, generalError, systemInfo,
                    List.of("a log"));
        }

        @Test
        void of_shouldCarryTheAgentsResult_withoutWhatTheOrchestratorAdds() {
            var step = new TestStepResult(LOGIN, FAILURE, "Wrong password", "The login page is shown", STEP_START, STEP_END);
            var systemInfo = new SystemInfo("PC", "Windows 11", "Chrome 140", "QA");

            var run = TestCaseRun.of(result(FAILED, List.of(), List.of(step), "Wrong password", systemInfo));

            assertThat(run).isEqualTo(new TestCaseRun(List.of(new StepRun("Log in", List.of("user"), "The dashboard is shown",
                    "The login page is shown", FAILURE, "Wrong password", STEP_START, STEP_END)), "", "Login", FAILED, "Wrong password",
                    List.of(), STEP_START, STEP_END, "Device: PC, OS: Windows 11, Browser: Chrome 140, Environment: QA", null, null, null,
                    List.of()));
        }

        @Test
        void of_shouldMakeTheRunAnError_withTheMessageOfTheFailedPrecondition() {
            var preconditions = List.of(new PreconditionResult("Open the app", true, null, STEP_START, STEP_END),
                    new PreconditionResult("Log in as admin", false, "No admin account", STEP_START, STEP_END));

            var run = TestCaseRun.of(result(FAILED, preconditions, List.of(), "Another error", null));

            assertThat(run.testExecutionStatus()).isEqualTo(ERROR);
            assertThat(run.generalErrorMessage()).isEqualTo("No admin account");
        }

        @Test
        void of_shouldKeepTheGeneralError_whenTheFailedPreconditionHasNoMessage() {
            var preconditions = List.of(new PreconditionResult("Log in as admin", false, null, STEP_START, STEP_END));

            var run = TestCaseRun.of(result(ERROR, preconditions, List.of(), "Precondition failed", null));

            assertThat(run.testExecutionStatus()).isEqualTo(ERROR);
            assertThat(run.generalErrorMessage()).isEqualTo("Precondition failed");
        }

        @Test
        void of_shouldKeepTheAgentsStatus_whenEveryPreconditionPassed() {
            var preconditions = List.of(new PreconditionResult("Open the app", true, null, STEP_START, STEP_END));

            var run = TestCaseRun.of(result(PASSED, preconditions, List.of(), null, null));

            assertThat(run.testExecutionStatus()).isEqualTo(PASSED);
            assertThat(run.generalErrorMessage()).isEmpty();
            assertThat(run.stepResults()).isEmpty();
        }

        @Test
        void of_shouldLeaveTheAbsentTimesOut_andWriteAnEmptyGeneralError() {
            var result = new TestExecutionResult("Login", ERROR, List.of(), List.of(), null, null, null, null, null);

            var run = TestCaseRun.of(result);

            assertThat(run.startTimestamp()).isNull();
            assertThat(run.endTimestamp()).isNull();
            assertThat(run.generalErrorMessage()).isEmpty();
            assertThat(run.systemDescription()).isNull();
        }

        @Test
        void of_shouldDescribeOnlyThePresentPartsOfTheSystem_andNoSystemWithoutAnyPart() {
            var partial = TestCaseRun.of(result(PASSED, List.of(), List.of(), null, new SystemInfo(null, "Linux", " ", "Dev")));
            var empty = TestCaseRun.of(result(PASSED, List.of(), List.of(), null, new SystemInfo(null, null, "", null)));

            assertThat(partial.systemDescription()).isEqualTo("OS: Linux, Environment: Dev");
            assertThat(empty.systemDescription()).isNull();
        }

        @Test
        void of_shouldKeepTheStatusOfEveryStep() {
            var steps = List.of(new TestStepResult(LOGIN, SUCCESS, null, "Shown", STEP_START, STEP_END),
                    new TestStepResult(LOGIN, TestStepResultStatus.ERROR, "Timeout", null, STEP_START, STEP_END));

            assertThat(TestCaseRun.of(result(ERROR, List.of(), steps, "Timeout", null)).stepResults())
                    .extracting(StepRun::executionStatus).containsExactly(SUCCESS, TestStepResultStatus.ERROR);
        }
    }

    @Nested
    class StepRunTests {
        @Test
        void of_shouldTakeTheAbsentFieldsOfTheStepAndItsResultAsEmpty() {
            var step = new TestStepResult(new TestStep("Open the page", null, null), SUCCESS, null, null, null, null);

            assertThat(StepRun.of(step)).isEqualTo(new StepRun("Open the page", List.of(), "", "", SUCCESS, "", null, null));
        }

        @Test
        void constructor_shouldRequireTheDescriptionAndTheStatus() {
            assertThatThrownBy(() -> new StepRun(null, List.of(), "", "", SUCCESS, "", null, null))
                    .isInstanceOf(NullPointerException.class).hasMessage("stepDescription is required");
            assertThatThrownBy(() -> new StepRun("Open", List.of(), "", "", null, "", null, null))
                    .isInstanceOf(NullPointerException.class).hasMessage("executionStatus is required");
        }
    }

    @Nested
    class PreconditionRunTests {
        @Test
        void of_shouldCarryThePrecondition_withAnAbsentMessageAsEmpty() {
            var result = new PreconditionResult("Open the app", false, null, START, END);

            assertThat(PreconditionRun.of(result)).isEqualTo(new PreconditionRun("Open the app", false, "", START, END));
        }

        @Test
        void json_shouldBeCamelCase() throws Exception {
            var json = JSON.readTree(JsonMappers.toJson(new PreconditionRun("Open the app", true, "", START, null)));

            assertThat(json).isEqualTo(JSON.readTree("""
                    {"precondition": "Open the app", "success": true, "errorMessage": "",
                     "executionStartTimestamp": "2026-05-04T10:33:00+00:00", "executionEndTimestamp": null}"""));
        }
    }

    @Nested
    class FileArtifactTests {
        @Test
        void fileArtifact_shouldKeepItsOwnCopyOfTheBytes() {
            var bytes = new byte[]{1, 2, 3};
            var artifact = new FileArtifact("logs.txt", bytes, "text/plain");

            bytes[0] = 9;
            artifact.content()[1] = 9;

            assertThat(artifact.content()).containsExactly(1, 2, 3);
            assertThat(artifact.size()).isEqualTo(3);
        }

        @Test
        void fileArtifact_shouldEqualAnotherWithTheSameNameBytesAndMediaType() {
            var artifact = new FileArtifact("screen.png", new byte[]{1, 2}, "image/png");

            assertThat(artifact).isEqualTo(new FileArtifact("screen.png", new byte[]{1, 2}, "image/png"))
                    .hasSameHashCodeAs(new FileArtifact("screen.png", new byte[]{1, 2}, "image/png"))
                    .isNotEqualTo(new FileArtifact("screen.png", new byte[]{1, 3}, "image/png"))
                    .isNotEqualTo(new FileArtifact("other.png", new byte[]{1, 2}, "image/png"))
                    .isNotEqualTo(new FileArtifact("screen.png", new byte[]{1, 2}, "image/jpeg"));
        }

        @Test
        void toString_shouldNameTheFileAndItsSize_withoutItsBytes() {
            assertThat(new FileArtifact("screen.png", new byte[]{1, 2}, "image/png"))
                    .hasToString("FileArtifact[name=screen.png, mediaType=image/png, size=2]");
        }
    }

    @Nested
    class ExecutionLogFilesTests {
        private static final String TEXT_TYPE = "text/plain";

        @Test
        void of_shouldReturnTheTextsOfTheLogFiles_inTheirOrder() {
            var artifacts = List.of(textFile("execution_logs.txt", "first"), textFile("screenshot.png", "image"),
                    textFile("agent-logs.md", "second"), textFile("logs.log", "third"));

            assertThat(ExecutionLogFiles.of(artifacts)).containsExactly("first", "second", "third");
        }

        @ParameterizedTest
        @ValueSource(strings = {"Execution_LOGS.txt", "LogS.md", "run.logs.log"})
        void of_shouldFindTheLogsPartOfTheName_inAnyCase(String name) {
            assertThat(ExecutionLogFiles.of(List.of(textFile(name, "text")))).containsExactly("text");
        }

        @ParameterizedTest
        @ValueSource(strings = {"logs.TXT", "logs.Log", "logs.MD", "logs.json", "logs", "log.txt", "execution.txt", "logs.txt.gz", ""})
        void of_shouldLeaveOutAFile_whenItsNameLacksLogsOrALogExtensionOfTheExactCase(String name) {
            assertThat(ExecutionLogFiles.of(List.of(textFile(name, "text")))).isEmpty();
        }

        @Test
        void of_shouldLeaveOutAnEmptyLogFile() {
            assertThat(ExecutionLogFiles.of(List.of(new FileArtifact("logs.txt", new byte[0], TEXT_TYPE)))).isEmpty();
        }

        @Test
        void of_shouldReturnNothing_whenThereAreNoArtifacts() {
            assertThat(ExecutionLogFiles.of(List.of())).isEmpty();
        }

        @Test
        void of_shouldKeepTheTextAsDecoded_byteOrderMarkAndLineEndsIncluded() {
            var bytes = "﻿line one\r\nline two é 😀\n".getBytes(UTF_8);

            assertThat(ExecutionLogFiles.of(List.of(new FileArtifact("logs.txt", bytes, TEXT_TYPE))))
                    .containsExactly("﻿line one\r\nline two é 😀\n");
        }

        @Test
        void of_shouldLeaveOutAnUndecodableLogFileWithAWarning_andKeepTheOthers() {
            var invalidStartByte = new FileArtifact("bad_logs.txt", new byte[]{(byte) 0xFF, 'a'}, TEXT_TYPE);
            var encodedSurrogate = new FileArtifact("surrogate_logs.txt", new byte[]{(byte) 0xED, (byte) 0xA0, (byte) 0x80}, TEXT_TYPE);
            var overlongSlash = new FileArtifact("overlong_logs.txt", new byte[]{(byte) 0xC0, (byte) 0xAF}, TEXT_TYPE);
            var texts = new ArrayList<String>();

            var messages = loggedMessagesOf(TestCaseRun.class,
                    () -> texts.addAll(ExecutionLogFiles.of(List.of(invalidStartByte, textFile("logs.txt", "kept"), encodedSurrogate,
                            overlongSlash))));

            assertThat(texts).containsExactly("kept");
            assertThat(messages).hasSize(3).allSatisfy(message -> assertThat(message).startsWith("Failed to decode logs from artifact '"));
            assertThat(messages.getFirst()).startsWith("Failed to decode logs from artifact 'bad_logs.txt': ")
                    .contains("MalformedInputException");
        }

        private static FileArtifact textFile(String name, String text) {
            return new FileArtifact(name, text.getBytes(UTF_8), TEXT_TYPE);
        }
    }
}
