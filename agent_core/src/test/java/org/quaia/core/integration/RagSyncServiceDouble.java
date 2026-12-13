// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;

import static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder.responseDefinition;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;

/**
 * The local RAG sync service: it answers every sync request with a completed run, as its routes do, after the run's side effect a test
 * gives it, or with the status and body a test sets for a source; it records what it received.
 */
public final class RagSyncServiceDouble extends WireMockDouble {
    private static final String SYNC_PATH = "/sync/%s";
    private static final String ANY_SOURCE = "[a-z_]+";

    private final CompletedRuns completedRuns;

    public RagSyncServiceDouble() {
        this(new CompletedRuns());
    }

    private RagSyncServiceDouble(CompletedRuns completedRuns) {
        super(completedRuns);
        this.completedRuns = completedRuns;
        answerCompletedAfter(Duration.ZERO);
    }

    /** From now on every completed run of any source answers only after the delay, as a run that takes that long. */
    public void answerCompletedAfter(@NotNull Duration delay) {
        server.stubFor(post(urlPathMatching(SYNC_PATH.formatted(ANY_SOURCE)))
                .willReturn(aResponse().withTransformers(CompletedRuns.NAME).withFixedDelay((int) delay.toMillis())));
    }

    /** From now on every completed run first has the side effect, given the source and the request body, as the run's own writes. */
    public void onEachCompletedRun(@NotNull BiConsumer<String, JsonNode> sideEffect) {
        completedRuns.sideEffect = sideEffect;
    }

    /** From now on every sync request of the source is answered with the status and the JSON body, e.g. 409 for a held lock. */
    public void answer(@NotNull String source, int status, @NotNull String body) {
        server.stubFor(post(urlPathEqualTo(SYNC_PATH.formatted(source)))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    /** The bodies of the sync requests of the source (e.g. {@code jira}), in the order they arrived. */
    public @NotNull List<JsonNode> syncRequests(@NotNull String source) {
        return requests(postRequestedFor(urlEqualTo(SYNC_PATH.formatted(source)))).stream().map(WireMockDouble::bodyOf).toList();
    }

    /** The {@code X-API-Key} values of the sync requests of the source, in the order they arrived. */
    public @NotNull List<String> apiKeys(@NotNull String source) {
        return requests(postRequestedFor(urlEqualTo(SYNC_PATH.formatted(source)))).stream()
                .map(request -> request.getHeader("X-API-Key"))
                .toList();
    }

    /** Answers a sync request with a completed run once the run's side effect is done. */
    private static final class CompletedRuns implements ResponseDefinitionTransformerV2 {
        static final String NAME = "completed-sync-runs";
        private static final String COMPLETED_ANSWER = """
                {"message": "Sync completed.", "details": {"status": "completed", "processedCount": 0, "errorCount": 0}}""";

        private volatile BiConsumer<String, JsonNode> sideEffect = (_, _) -> {
        };

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            var request = serveEvent.getRequest();
            var source = request.getUrl().split("\\?", 2)[0].substring(SYNC_PATH.formatted("").length());
            sideEffect.accept(source, bodyOf(request));
            return responseDefinition().withStatus(200).withHeader("Content-Type", "application/json").withBody(COMPLETED_ANSWER)
                    .withFixedDelay(serveEvent.getResponseDefinition().getFixedDelayMilliseconds()).build();
        }
    }
}
