// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.orchestrator.integration.OrchestratorStack.DESIGN_AGENT;
import static org.quaia.orchestrator.integration.OrchestratorStack.JSON;

/** The update of a project's test case index that the design route runs through the sync service before it sends the design. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesignIndexUpdateIntegrationTest {
    private static final String ROUTE = "/story-ready-for-test-case-generation";
    private static final String TEST_CASES = "test_cases";

    private OrchestratorStack stack;

    @BeforeAll
    void startTheStack() {
        stack = new OrchestratorStack();
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    // Each test designs a story of its own project, since the sync service double leaves the project's lock to its expiry.
    @Test
    void design_shouldSyncTheProjectsTestCasesUnderItsLockFirst_andTellTheAgentTheIndexIsUpdated_whenTheSyncCompletes() {
        var answer = stack.webhook(ROUTE, Map.of("issueKey", "INDEXED-7"));

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(answer.json()).isEqualTo(JSON.valueToTree(Map.of("message", "Test case design for Jira user story INDEXED-7 completed.",
                "testCaseKeys", List.of("HARNESS-T1"), "reviewIterations", 1, "stopReason", "converged")));
        assertThat(stack.ragSync.syncRequests(TEST_CASES)).filteredOn(request -> request.path("projectKey").asText().equals("INDEXED"))
                .singleElement().satisfies(request -> assertThat(request.path("lockToken").asText()).isNotEmpty());
        assertThat(designRequestOf("INDEXED-7").path("existingTestCasesNotUpdated").asBoolean()).isFalse();
    }

    @Test
    void design_shouldGoOnAndTellTheAgentTheIndexIsNotUpdated_whenTheSyncServiceFails() {
        stack.ragSync.answer(TEST_CASES, 500, "{\"detail\": \"Zephyr refused the listing.\"}");

        var answer = stack.webhook(ROUTE, Map.of("issueKey", "UNINDEXED-3"));

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(designRequestOf("UNINDEXED-3").path("existingTestCasesNotUpdated").asBoolean()).isTrue();
    }

    private JsonNode designRequestOf(String storyKey) {
        return stack.agents.get(DESIGN_AGENT).sentData().stream().filter(data -> data.path("storyKey").asText().equals(storyKey))
                .findFirst().orElseThrow(() -> new AssertionError("No design of %s was sent".formatted(storyKey)));
    }
}
