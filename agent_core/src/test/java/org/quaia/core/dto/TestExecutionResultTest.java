// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;

import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;

class TestExecutionResultTest {

        @Test
        void shouldInitializeCorrectly() {
                String testCaseName = "Test Case 1";
                TestExecutionResult.TestExecutionStatus status = PASSED;
                List<PreconditionResult> preconditions = Collections.emptyList();
                List<TestStepResult> steps = Collections.emptyList();
                Instant start = Instant.now();
                Instant end = start.plusSeconds(1);
                String error = null;

                TestExecutionResult result = new TestExecutionResult(testCaseName, status, preconditions, steps, start,
                                end,
                                error, null, null);

                assertThat(result.testCaseName()).isEqualTo(testCaseName);
                assertThat(result.testExecutionStatus()).isEqualTo(status);
                assertThat(result.preconditionResults()).isEqualTo(preconditions);
                assertThat(result.stepResults()).isEqualTo(steps);
                assertThat(result.executionStartTimestamp()).isEqualTo(start);
                assertThat(result.executionEndTimestamp()).isEqualTo(end);
                assertThat(result.generalErrorMessage()).isNull();
        }

        @Test
        void testEqualsAndHashCode() {
                Instant now = Instant.now();
                TestExecutionResult result1 = new TestExecutionResult("TC1", PASSED, Collections.emptyList(),
                                Collections.emptyList(), now, now, null, null, null);
                TestExecutionResult result2 = new TestExecutionResult("TC1", PASSED, Collections.emptyList(),
                                Collections.emptyList(), now, now, null, null, null);
                TestExecutionResult result3 = new TestExecutionResult("TC2", FAILED, Collections.emptyList(),
                                Collections.emptyList(), now, now, "Error", null, null);

                assertThat(result1).isEqualTo(result2);
                assertThat(result1.hashCode()).isEqualTo(result2.hashCode());
                assertThat(result1).isNotEqualTo(result3);
        }

        @Test
        void testToString_WithStepsAndPreconditions() {
                PreconditionResult precondition = new PreconditionResult("Precond 1", true, null, Instant.now(),
                                Instant.now());
                TestStep step = new TestStep("Action", Collections.emptyList(), "Verification");
                TestStepResult stepResult = new TestStepResult(step, TestStepResult.TestStepResultStatus.SUCCESS, null,
                                null,
                                Instant.now(), Instant.now());

                TestExecutionResult result = new TestExecutionResult(
                                "Complex Test",
                                PASSED,
                                List.of(precondition),
                                List.of(stepResult),
                                Instant.now(),
                                Instant.now(),
                                null,
                                null,
                                null);

                String str = result.toString();
                assertThat(str).contains("Test Case: Complex Test");
                assertThat(str).contains("Execution Result: PASSED");
                assertThat(str).contains("Preconditions:");
                assertThat(str).contains("Precond 1");
                assertThat(str).contains("Steps:");
                assertThat(str).contains("Action");
        }

        @Test
        void testToString_Failed() {
                TestExecutionResult result = new TestExecutionResult(
                                "Failed Test",
                                FAILED,
                                Collections.emptyList(),
                                Collections.emptyList(),
                                Instant.now(),
                                Instant.now(),
                                "Something went wrong",
                                null,
                                null);

                String str = result.toString();
                assertThat(str).contains("Test Case: Failed Test");
                assertThat(str).contains("Execution Result: FAILED");
                assertThat(str).contains("Error Message: Something went wrong");
                assertThat(str).contains("No steps were executed");
        }

    @Nested
    class TestStepResultTests {
        @Test
        void shouldInitializeCorrectly() {
            TestStep step = new TestStep("Action", Collections.emptyList(), "Verification");
            TestStepResult.TestStepResultStatus status = SUCCESS;
            String error = "None";
            String actual = "Done";
            Instant start = Instant.now();
            Instant end = start.plusSeconds(1);

            TestStepResult result = new TestStepResult(step, status, error, actual, start, end);

            assertThat(result.testStep()).isEqualTo(step);
            assertThat(result.executionStatus()).isEqualTo(status);
            assertThat(result.errorMessage()).isEqualTo(error);
            assertThat(result.actualResult()).isEqualTo(actual);
            assertThat(result.executionStartTimestamp()).isEqualTo(start);
            assertThat(result.executionEndTimestamp()).isEqualTo(end);
        }

        @Test
        void testEqualsAndHashCode() {
            TestStep step = new TestStep("Action", Collections.emptyList(), "Verification");
            Instant now = Instant.now();
            TestStepResult result1 = new TestStepResult(step, SUCCESS, null, null, now, now);
            TestStepResult result2 = new TestStepResult(step, SUCCESS, null, null, now, now);
            TestStepResult result3 = new TestStepResult(step, FAILURE, "Error", null, now, now);

            assertThat(result1).isEqualTo(result2);
            assertThat(result1.hashCode()).isEqualTo(result2.hashCode());
            assertThat(result1).isNotEqualTo(result3);
        }

        @Test
        void testToString_Success() {
            TestStep step = new TestStep("Action", Collections.emptyList(), "Verification");
            TestStepResult result = new TestStepResult(step, SUCCESS, null, null, Instant.now(), Instant.now());

            String str = result.toString();
            assertThat(str).contains("TestStepResult:");
            assertThat(str).contains("Step: " + step);
            assertThat(str).contains("Status: SUCCESS");
            assertThat(str).doesNotContain("Error:");
        }

        @Test
        void testToString_Failure() {
            TestStep step = new TestStep("Action", Collections.emptyList(), "Verification");
            TestStepResult result = new TestStepResult(step, FAILURE, "Some error", null, Instant.now(), Instant.now());

            String str = result.toString();
            assertThat(str).contains("Status: FAILURE");
            assertThat(str).contains("Error: Some error");
        }
    }

    @Nested
    class PreconditionResultTests {
        @Test
        void testAccessors() {
            Instant start = Instant.now();
            Instant end = start.plusSeconds(1);
            PreconditionResult result = new PreconditionResult("pre", true, "err", start, end);

            assertThat(result.precondition()).isEqualTo("pre");
            assertThat(result.success()).isTrue();
            assertThat(result.errorMessage()).isEqualTo("err");
            assertThat(result.executionStartTimestamp()).isEqualTo(start);
            assertThat(result.executionEndTimestamp()).isEqualTo(end);
        }

        @Test
        void testEqualsAndHashCode() {
            Instant now = Instant.now();
            PreconditionResult r1 = new PreconditionResult("p", true, "e", now, now);
            PreconditionResult r2 = new PreconditionResult("p", true, "e", now, now);
            PreconditionResult r3 = new PreconditionResult("x", false, "y", null, null);

            assertThat(r1).isEqualTo(r2);
            assertThat(r1).hasSameHashCodeAs(r2);
            assertThat(r1).isNotEqualTo(r3);
            assertThat(r1).isNotEqualTo(null);
        }

        @Test
        void testToString() {
            PreconditionResult result = new PreconditionResult("p", true, "e", null, null);
            assertThat(result.toString()).contains("PreconditionResult", "p", "true", "e");
        }
    }
}
