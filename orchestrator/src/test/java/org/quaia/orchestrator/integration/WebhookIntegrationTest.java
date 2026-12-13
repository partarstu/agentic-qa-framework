// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.integration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.quaia.orchestrator.integration.OrchestratorStack.Answer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.orchestrator.integration.OrchestratorStack.PROJECT_KEY;
import static org.quaia.orchestrator.integration.OrchestratorStack.SPACE_KEY;

/** The sync locks of the webhooks under concurrent requests. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebhookIntegrationTest {
    private OrchestratorStack stack;

    @BeforeAll
    void startTheStack() {
        stack = new OrchestratorStack();
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @AfterEach
    void answerSyncsAtOnce() {
        stack.ragSync.answerCompletedAfter(Duration.ZERO);
    }

    @Test
    void concurrentConfluenceSyncs_shouldYieldExactlyOne409_whileTheFirstRunHoldsTheSpacesLock() throws Exception {
        assertThat(syncTwiceAtOnce("/update-confluence-db", Map.of("spaceKey", SPACE_KEY))).containsExactly(200, 409);
    }

    @Test
    void concurrentTestCaseSyncs_shouldYieldExactlyOne409_whileTheFirstRunHoldsTheProjectsLock() throws Exception {
        assertThat(syncTwiceAtOnce("/update-test-case-db", Map.of("projectKey", PROJECT_KEY))).containsExactly(200, 409);
    }

    // The sync service holds its answer while the run goes on, so the second request meets the lock of the first.
    private List<Integer> syncTwiceAtOnce(String path, Map<String, String> payload) throws Exception {
        stack.ragSync.answerCompletedAfter(Duration.ofSeconds(2));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Answer>> answers = List.of(executor.submit(() -> stack.webhook(path, payload)),
                    executor.submit(() -> stack.webhook(path, payload)));
            var statuses = new ArrayList<Integer>();
            for (var answer : answers) {
                statuses.add(answer.get(2, MINUTES).status());
            }
            return statuses.stream().sorted().toList();
        }
    }
}
