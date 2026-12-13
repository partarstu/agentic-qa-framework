// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.junit.jupiter.api.Test;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestExecutionResult.SystemInfo;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DtoTest {

    @Test
    void testEmptyExecutionResult() {
        EmptyExecutionResult successResult = new EmptyExecutionResult(true, null);
        assertThat(successResult.executionSuccess()).isTrue();
        assertThat(successResult.message()).isNull();

        EmptyExecutionResult failureResult = new EmptyExecutionResult(false, "something went wrong");
        assertThat(failureResult.executionSuccess()).isFalse();
        assertThat(failureResult.message()).isEqualTo("something went wrong");

        assertThat(EmptyExecutionResult.endExecutionAndGetFinalResult(successResult)).isEqualTo(successResult);
    }

    @Test
    void testVerificationExecutionResult() {
        VerificationExecutionResult result = new VerificationExecutionResult(true, "success");
        assertThat(result.success()).isTrue();
        assertThat(result.message()).isEqualTo("success");
        assertThat(VerificationExecutionResult.endExecutionAndGetFinalResult(result)).isEqualTo(result);
    }

    @Test
    void testSystemInfo() {
        SystemInfo info = new SystemInfo("device", "os", "browser", "env");
        assertThat(info.device()).isEqualTo("device");
        assertThat(info.osVersion()).isEqualTo("os");
        assertThat(info.browser()).isEqualTo("browser");
        assertThat(info.environment()).isEqualTo("env");
    }

    @Test
    void testTestCase() {
        TestCase testCase = new TestCase("name", List.of(new Precondition("p1", List.of())),
                List.of(new DataEntry("user", "bob")), List.of());
        assertThat(testCase.name()).isEqualTo("name");
        assertThat(testCase.preconditions()).containsExactly(new Precondition("p1", List.of()));
        assertThat(testCase.testData()).containsExactly(new DataEntry("user", "bob"));
        assertThat(testCase.testSteps()).isEmpty();
    }

    @Test
    void testTestCaseNormalisesMissingPreconditionsAndDataTable() {
        TestCase testCase = new TestCase("name", null, null, List.of());

        assertThat(testCase.preconditions()).isEmpty();
        assertThat(testCase.testData()).isEmpty();
    }

    @Test
    void testPreconditionNormalisesMissingRelevantData() {
        Precondition precondition = new Precondition("the user is logged in", null);

        assertThat(precondition.relevantData()).isEmpty();
    }
}
