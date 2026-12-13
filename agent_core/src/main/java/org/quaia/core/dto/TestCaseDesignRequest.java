// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;

import static org.quaia.core.clients.jira.JiraRestClient.isIssueKey;
import static org.quaia.core.clients.jira.JiraRestClient.quotableKey;

/**
 * The structured data of a test case design task: the key of the Jira user story to design the test cases of and whether the index of
 * the project's existing test cases could not be updated before it, and nothing else, so a caller cannot pass the state of a design.
 *
 * @param existingTestCasesNotUpdated true when the update of the index failed, false (also when the field is absent) otherwise
 */
public record TestCaseDesignRequest(@NotNull String storyKey, boolean existingTestCasesNotUpdated) {
    public TestCaseDesignRequest {
        if (storyKey == null) {
            throw new IllegalArgumentException("The story key is missing");
        }
        if (!isIssueKey(storyKey)) {
            throw new IllegalArgumentException("The story key '%s' is not a Jira issue key".formatted(quotableKey(storyKey)));
        }
    }
}
