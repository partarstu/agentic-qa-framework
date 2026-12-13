// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;
import java.util.stream.StreamSupport;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;

/** The embedding service: it answers every text with the same dense vector of {@link #DIMENSION} values and records the texts. */
public final class EmbeddingServiceDouble extends WireMockDouble {
    public static final int DIMENSION = 4;
    public static final String MODEL = "smoke-embedding-model";
    public static final String DOCUMENT_ENDPOINT = "/embed-document-text";
    public static final String QUERY_ENDPOINT = "/embed-query-text";

    public EmbeddingServiceDouble() {
        this(DYNAMIC_PORT);
    }

    /** Starts the double on the port, for a stack whose services reach the embedding service at a fixed address. */
    public EmbeddingServiceDouble(int port) {
        super(port);
        var vector = String.join(", ", Collections.nCopies(DIMENSION, "0.5"));
        var answer = """
                {"model": "%s", "embeddings": [{{#each (jsonPath request.body '$.texts')}}{{#unless @first}}, {{/unless}}\
                {"dense": [%s]}{{/each}}]}""".formatted(MODEL, vector);
        List.of(DOCUMENT_ENDPOINT, QUERY_ENDPOINT).forEach(endpoint -> server.stubFor(post(endpoint).willReturn(okJson(answer))));
    }

    /** The texts sent to the endpoint for embedding, in the order they arrived. */
    public @NotNull List<String> embeddedTexts(@NotNull String endpoint) {
        return embeddingCalls(endpoint).stream().flatMap(List::stream).toList();
    }

    /** The texts of each call of the endpoint, one list per call, in the order the calls arrived. */
    public @NotNull List<List<String>> embeddingCalls(@NotNull String endpoint) {
        return requests(postRequestedFor(urlEqualTo(endpoint))).stream()
                .map(request -> StreamSupport.stream(bodyOf(request).path("texts").spliterator(), false).map(JsonNode::asText).toList())
                .toList();
    }
}
