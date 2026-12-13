// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.utils.JsonMappers;

import java.time.Instant;
import java.util.List;

import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;

/** What the incident creation agent gets about a failed test case as the text of its request, followed by the files of its result. */
public record IncidentInput(@NotNull String projectKey,
                            @NotNull StoredTestCase testCase,
                            @NotNull String testExecutionResult,
                            @NotNull List<StepRun> testStepResults,
                            @Nullable Instant startTimestamp,
                            @NotNull List<DataEntry> dataRow,
                            @NotNull String systemDescription,
                            @NotNull String issuePriorityFieldId) {
    public IncidentInput {
        requireNonNull(projectKey, "projectKey is required");
        if (projectKey.isEmpty()) {
            throw new IllegalArgumentException("projectKey must have at least 1 character");
        }
        requireNonNull(testCase, "testCase is required");
        requireNonNull(testExecutionResult, "testExecutionResult is required");
        testStepResults = List.copyOf(requireNonNull(testStepResults, "testStepResults is required"));
        dataRow = List.copyOf(requireNonNullElse(dataRow, List.of()));
        requireNonNull(systemDescription, "systemDescription is required");
        requireNonNull(issuePriorityFieldId, "issuePriorityFieldId is required");
    }

    public @NotNull String toJson() {
        return JsonMappers.toJson(this);
    }
}
