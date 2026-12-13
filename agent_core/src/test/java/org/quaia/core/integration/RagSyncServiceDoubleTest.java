// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class RagSyncServiceDoubleTest {
    private final RagSyncServiceDouble ragSync = new RagSyncServiceDouble();
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() {
        http.close();
        ragSync.close();
    }

    @Test
    void sync_shouldAnswerACompletedRun_afterTheRunsSideEffect_andRecordTheRequest() throws Exception {
        var sideEffects = new CopyOnWriteArrayList<String>();
        ragSync.onEachCompletedRun((source, body) -> sideEffects.add("%s:%s".formatted(source, body.path("projectKey").asText())));

        var answer = sync("jira", "{\"projectKey\": \"HARNESS\"}");

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.body()).contains("\"status\": \"completed\"");
        assertThat(sideEffects).containsExactly("jira:HARNESS");
        assertThat(ragSync.syncRequests("jira")).extracting(body -> body.path("projectKey").asText()).containsExactly("HARNESS");
        assertThat(ragSync.apiKeys("jira")).containsExactly("internal-key");
    }

    @ParameterizedTest
    @ValueSource(ints = {409, 422, 503})
    void answer_shouldAnswerOnlyThatSourceWithTheStatusAndBody(int status) throws Exception {
        ragSync.answer("confluence", status, "{\"detail\": \"refused\"}");

        var refused = sync("confluence", "{\"spaceKey\": \"DOC\"}");
        var other = sync("test_cases", "{\"projectKey\": \"HARNESS\"}");

        assertThat(refused.statusCode()).isEqualTo(status);
        assertThat(refused.body()).isEqualTo("{\"detail\": \"refused\"}");
        assertThat(other.statusCode()).isEqualTo(200);
    }

    @Test
    void answerCompletedAfter_shouldHoldTheAnswerForTheDelay_withTheSideEffectStillDone() throws Exception {
        var sideEffects = new CopyOnWriteArrayList<JsonNode>();
        ragSync.onEachCompletedRun((_, body) -> sideEffects.add(body));
        ragSync.answerCompletedAfter(Duration.ofMillis(400));

        var started = System.nanoTime();
        var answer = sync("sharepoint", "{\"driveId\": \"drive\"}");

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(400));
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(sideEffects).hasSize(1);
        assertThat(ragSync.syncRequests("sharepoint")).hasSize(1);
    }

    private HttpResponse<String> sync(String source, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("%s/sync/%s".formatted(ragSync.baseUrl(), source)))
                .header("Content-Type", "application/json")
                .header("X-API-Key", "internal-key")
                .POST(BodyPublishers.ofString(body))
                .build();
        return http.send(request, BodyHandlers.ofString());
    }
}
