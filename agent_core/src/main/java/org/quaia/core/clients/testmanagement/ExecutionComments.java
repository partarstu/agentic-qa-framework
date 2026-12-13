// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;
import org.quaia.core.dto.TestCaseRun;

import java.util.ArrayList;

import static java.util.stream.Collectors.joining;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;

final class ExecutionComments {

    private ExecutionComments() {
    }

    /**
     * The comment of an execution: the general error of a run that did not pass, the incident created for it and the duplicates found
     * instead, each part only when the run names it and the parts apart by the paragraph break.
     */
    static String of(TestCaseRun result, String paragraphBreak) {
        var parts = new ArrayList<String>();
        if (result.testExecutionStatus() != PASSED) {
            parts.add(result.generalErrorMessage());
        }
        var incident = result.incidentCreationResult();
        if (incident != null) {
            if (incident.incidentKey() != null && !incident.incidentKey().isEmpty()) {
                parts.add("Incident created: " + incident.incidentKey());
            }
            if (!incident.duplicates().isEmpty()) {
                var duplicateKeys = incident.duplicates().stream().map(DuplicateIssue::issueKey).collect(joining(", "));
                parts.add("Potential duplicates found: %s".formatted(duplicateKeys));
            }
        }
        return parts.stream().filter(part -> !part.isBlank()).collect(joining(paragraphBreak));
    }
}
