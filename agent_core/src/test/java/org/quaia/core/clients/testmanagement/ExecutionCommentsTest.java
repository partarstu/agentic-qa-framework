// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;

class ExecutionCommentsTest {
    private static final String ZEPHYR_PARAGRAPH_BREAK = "<br><br>";
    private static final String XRAY_PARAGRAPH_BREAK = "\n\n";
    private static final List<DuplicateIssue> DUPLICATES = List.of(new DuplicateIssue("10042", "KAN-42", "Same"),
            new DuplicateIssue(null, "KAN-43", "Close"));

    @ParameterizedTest
    @NullAndEmptySource
    void of_shouldNameOnlyTheDuplicates_whenTheIncidentHasNoKey(String incidentKey) {
        var result = run(FAILED, "Step 2 failed", new IncidentCreationResult(null, null, incidentKey, DUPLICATES));

        assertThat(ExecutionComments.of(result, ZEPHYR_PARAGRAPH_BREAK))
                .isEqualTo("Step 2 failed<br><br>Potential duplicates found: KAN-42, KAN-43");
        assertThat(ExecutionComments.of(result, XRAY_PARAGRAPH_BREAK))
                .isEqualTo("Step 2 failed\n\nPotential duplicates found: KAN-42, KAN-43");
    }

    @Test
    void of_shouldNameTheIncidentAfterAParagraphBreak_whenNoDuplicateWasFound() {
        var result = run(FAILED, "Step 2 failed", new IncidentCreationResult(null, 10_077L, "KAN-77", List.of()));

        assertThat(ExecutionComments.of(result, ZEPHYR_PARAGRAPH_BREAK)).isEqualTo("Step 2 failed<br><br>Incident created: KAN-77");
        assertThat(ExecutionComments.of(result, XRAY_PARAGRAPH_BREAK)).isEqualTo("Step 2 failed\n\nIncident created: KAN-77");
    }

    @Test
    void of_shouldSetTheErrorTheIncidentAndTheDuplicatesApartByParagraphBreaks_whenTheRunNamesAll() {
        var result = run(FAILED, "Step 2 failed", new IncidentCreationResult(null, 10_077L, "KAN-77", DUPLICATES));

        assertThat(ExecutionComments.of(result, ZEPHYR_PARAGRAPH_BREAK))
                .isEqualTo("Step 2 failed<br><br>Incident created: KAN-77<br><br>Potential duplicates found: KAN-42, KAN-43");
    }

    @Test
    void of_shouldBeTheGeneralErrorAlone_whenTheRunNamesNoIncident() {
        assertThat(ExecutionComments.of(run(FAILED, "Step 2 failed", null), ZEPHYR_PARAGRAPH_BREAK)).isEqualTo("Step 2 failed");
    }

    @Test
    void of_shouldStartWithTheDuplicates_whenAPassedRunLeavesOutItsGeneralError() {
        var result = run(PASSED, "Step 2 failed", new IncidentCreationResult(null, null, "", DUPLICATES));

        assertThat(ExecutionComments.of(result, XRAY_PARAGRAPH_BREAK)).isEqualTo("Potential duplicates found: KAN-42, KAN-43");
    }

    @Test
    void of_shouldStartWithTheIncident_whenAFailedRunHasAnEmptyGeneralError() {
        var result = run(FAILED, "", new IncidentCreationResult(null, 10_077L, "KAN-77", List.of()));

        assertThat(ExecutionComments.of(result, ZEPHYR_PARAGRAPH_BREAK)).isEqualTo("Incident created: KAN-77");
    }

    private static TestCaseRun run(TestExecutionStatus status, String generalError, IncidentCreationResult incident) {
        return new TestCaseRun(List.of(), "KAN-T1", "Login", status, generalError, List.of(), null, null, null, incident, null, null,
                List.of());
    }
}
