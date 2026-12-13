// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding.integration;

import io.avaje.inject.BeanScope;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.EmbeddingServiceCall;
import org.quaia.embedding.EmbeddingConfig;
import org.quaia.embedding.EmbeddingServer;
import org.quaia.embedding.TextEmbeddingModel;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.embedding.TestTextEmbeddingModels.MODEL_NAME;
import static org.quaia.embedding.TestTextEmbeddingModels.copyTokenizerFile;
import static org.quaia.embedding.TestTextEmbeddingModels.echoedVectorOf;
import static org.quaia.embedding.TestTextEmbeddingModels.echoingTokenIds;
import static org.quaia.embedding.TestTextEmbeddingModels.echoingTokenIdsFrom;

/** The embedding service end to end over HTTP, on the real tokenizer with an encoder that answers the token ids it receives. */
@Tag("integration")
class EmbeddingIntegrationTest {
    private static final String KEY = "smoke-internal-key";
    private static final String DOCUMENT_PATH = "/embed-document-text";
    private static final String QUERY_PATH = "/embed-query-text";
    private static final String TWO_TEXTS = "{\"texts\": [\"Login fails with an empty password.\", \"Reset the password by mail.\"]}";

    private BeanScope scope;
    private int port;

    @AfterEach
    void stop() {
        if (scope != null) {
            scope.close();
        }
    }

    @Test
    void ready_shouldAnswer503WhileTheModelCannotLoad_andReadyOnceItCan(@TempDir Path modelDirectory) throws Exception {
        start(KEY, echoingTokenIdsFrom(modelDirectory));

        var notReady = get("/ready");
        copyTokenizerFile(modelDirectory);
        var ready = get("/ready");

        assertThat(notReady.statusCode()).isEqualTo(503);
        assertThat(notReady.body()).isEqualTo("{\"detail\":\"Model not ready\"}");
        assertThat(ready.statusCode()).isEqualTo(200);
        assertThat(ready.body()).isEqualTo("{\"status\":\"ready\"}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /embed-document-text | 'title: none | text: '
            /embed-query-text    | 'task: search result | query: '
            """)
    void embed_shouldAnswerOneVectorPerTextEncodedAfterThePromptOfItsRoute_withTheModelsName(String path, String prompt)
            throws Exception {
        start(KEY, echoingTokenIds());

        var response = post(path, TWO_TEXTS, KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        var answer = fromJson(response.body(), EmbeddingServiceCall.Response.class);
        assertThat(answer.model()).isEqualTo(MODEL_NAME);
        assertThat(answer.embeddings()).extracting(EmbeddingServiceCall.Embedding::dense).containsExactly(
                echoedVectorOf(prompt.concat("Login fails with an empty password.")),
                echoedVectorOf(prompt.concat("Reset the password by mail.")));
    }

    @Test
    void embed_shouldAnswerWithoutAKey_whenNoKeyIsConfigured() throws Exception {
        start(null, echoingTokenIds());

        var response = post(QUERY_PATH, TWO_TEXTS, null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(fromJson(response.body(), EmbeddingServiceCall.Response.class).embeddings()).hasSize(2);
    }

    @Test
    void embed_shouldAnswer500WhileTheModelCannotLoad_andTheVectorsOnceItCan(@TempDir Path modelDirectory) throws Exception {
        start(KEY, echoingTokenIdsFrom(modelDirectory));

        var failed = post(DOCUMENT_PATH, TWO_TEXTS, KEY);
        copyTokenizerFile(modelDirectory);
        var answered = post(DOCUMENT_PATH, TWO_TEXTS, KEY);

        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(failed.body()).isEqualTo("{\"detail\":\"Internal Server Error\"}");
        assertThat(answered.statusCode()).isEqualTo(200);
        assertThat(fromJson(answered.body(), EmbeddingServiceCall.Response.class).embeddings()).hasSize(2);
    }

    private void start(@Nullable String configuredKey, TextEmbeddingModel model) {
        port = freePort();
        var environment = new HashMap<>(Map.of("PORT", String.valueOf(port)));
        if (configuredKey != null) {
            environment.put("INTERNAL_SERVICE_API_KEY", configuredKey);
        }
        var config = new EmbeddingConfig(environment(environment));
        scope = BeanScope.builder()
                .bean(EmbeddingConfig.class, config)
                .bean(AgentConfig.class, config)
                .bean(TextEmbeddingModel.class, model)
                .build();
        scope.get(EmbeddingServer.class).start();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).GET().build());
    }

    private HttpResponse<String> post(String path, String body, @Nullable String key) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
        if (key != null) {
            request.header("X-API-Key", key);
        }
        return send(request.build());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:%d%s".formatted(port, path));
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request, BodyHandlers.ofString());
        }
    }
}
