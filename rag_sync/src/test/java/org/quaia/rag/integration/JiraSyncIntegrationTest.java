// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.quaia.rag.integration.RagSyncStack.Answer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.rag.integration.RagSyncStack.fieldNamesOf;
import static org.quaia.rag.integration.RagSyncStack.CLOSED_ISSUE_KEY;
import static org.quaia.rag.integration.RagSyncStack.PROJECT_KEY;
import static org.quaia.rag.integration.RagSyncStack.STORY_KEY;
import static org.quaia.rag.integration.RagSyncStack.TICKETS_COLLECTION;

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JiraSyncIntegrationTest {
    private RagSyncStack stack;
    private Answer answer;

    @BeforeAll
    void syncTheProject() {
        stack = new RagSyncStack();
        answer = stack.sync("jira", Map.of("projectKey", PROJECT_KEY));
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @Test
    void sync_shouldUpsertTheSeededStoryIntoTheTicketsCollection_withOnlyTheDenseVector() {
        var story = pointOf(STORY_KEY);

        assertThat(story.path("payload").path("projectKey").asText()).isEqualTo(PROJECT_KEY);
        assertThat(story.path("payload").path("summary").asText()).isNotBlank();
        assertThat(fieldNamesOf(story.path("vector"))).containsExactly("dense");
        assertThat(stack.qdrant.collections()).contains(TICKETS_COLLECTION);
        var vectors = stack.qdrant.collectionParams(TICKETS_COLLECTION);
        assertThat(fieldNamesOf(vectors.path("vectors"))).containsExactly("dense");
        assertThat(vectors.path("sparse_vectors").isEmpty()).isTrue();
    }

    @Test
    void sync_shouldUpsertAnIssueInAPreviouslyExcludedStatus() {
        assertThat(pointOf(CLOSED_ISSUE_KEY).path("payload").path("status").asText()).isEqualTo("Closed");
    }

    private JsonNode pointOf(String issueKey) {
        return stack.qdrant.points(TICKETS_COLLECTION).stream()
                .filter(point -> point.path("payload").path("key").asText().equals(issueKey))
                .findFirst()
                .orElseThrow(() -> new AssertionError("%s never reached the tickets collection".formatted(issueKey)));
    }
}
