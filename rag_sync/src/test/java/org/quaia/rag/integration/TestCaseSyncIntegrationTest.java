// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.integration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.quaia.rag.integration.RagSyncStack.Answer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.rag.integration.RagSyncStack.PROJECT_KEY;
import static org.quaia.rag.integration.RagSyncStack.TEST_CASES_COLLECTION;

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestCaseSyncIntegrationTest {
    private RagSyncStack stack;
    private Answer answer;

    @BeforeAll
    void syncTheProject() {
        stack = new RagSyncStack();
        answer = stack.sync("test_cases", Map.of("projectKey", PROJECT_KEY));
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @Test
    void sync_shouldStoreTheTestCasesInTheTestCaseCollection_withTheDeterministicPayload() {
        assertThat(stack.payloads(TEST_CASES_COLLECTION)).hasSize(2).allSatisfy(payload -> {
            assertThat(payload.path("source").asText()).isEqualTo("test_case");
            assertThat(payload.path("projectKey").asText()).isEqualTo(PROJECT_KEY);
            assertThat(payload.path("testCaseKey").asText()).isNotBlank();
            assertThat(payload.path("contentHash").asText()).isNotBlank();
            assertThat(payload.path("indexedAt").asText()).isNotBlank();
        });
    }

    @Test
    void sync_shouldAnswer409_whileTheOrchestratorHoldsTheProjectsLock_andRunForTheHoldersToken() {
        var token = stack.acquireLock("test_cases", PROJECT_KEY);

        var refused = stack.sync("test_cases", Map.of("projectKey", PROJECT_KEY));
        var holder = stack.sync("test_cases", Map.of("projectKey", PROJECT_KEY, "lockToken", token));

        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.body().path("detail").asText()).isNotBlank();
        assertThat(holder.status()).isEqualTo(200);
        assertThat(holder.body().path("details").path("status").asText()).isEqualTo("completed");
    }
}
