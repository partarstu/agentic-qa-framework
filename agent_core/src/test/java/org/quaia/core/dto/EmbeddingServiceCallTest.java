// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.dto.EmbeddingServiceCall.Embedding;
import org.quaia.core.dto.EmbeddingServiceCall.Request;
import org.quaia.core.dto.EmbeddingServiceCall.Response;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.utils.JsonMappers.fromRequestBody;

class EmbeddingServiceCallTest {

    @Nested
    class RequestTests {

        @Test
        void fromRequestBody_shouldReadTheTexts_andIgnoreUnknownFields() {
            var request = fromRequestBody("{\"texts\": [\"a\", \"\"], \"model\": \"other\"}", Request.class);

            assertThat(request.texts()).containsExactly("a", "");
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', textBlock = """
                {}                          | texts is required
                {"texts": null}             | texts is required
                {"texts": []}               | texts must hold at least one text
                {"texts": [null]}           | texts must not hold a null
                {"texts": ["a", null]}      | texts must not hold a null
                """)
        void fromRequestBody_shouldRefuseTheBody_whenTheTextsAreMissingEmptyOrHoldANull(String body, String reason) {
            assertThatThrownBy(() -> fromRequestBody(body, Request.class))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(reason);
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"texts\": [1]}", "{\"texts\": [1.5]}", "{\"texts\": [false]}", "{\"texts\": [[\"a\"]]}",
                "{\"texts\": [{\"text\": \"a\"}]}", "{\"texts\": \"a\"}", "{\"texts\": [\"a\"]", "[]", "null"})
        void fromRequestBody_shouldRefuseTheBody_whenATextIsNoTextOrTheJsonIsMalformed(String body) {
            assertThatThrownBy(() -> fromRequestBody(body, Request.class)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void constructor_shouldCopyTheTexts() {
            var texts = new ArrayList<>(List.of("a"));

            var request = new Request(texts);
            texts.add("b");

            assertThat(request.texts()).containsExactly("a");
        }

        @Test
        void json_shouldWriteTheFieldTheServiceReads() {
            assertThat(new ObjectMapper().valueToTree(new Request(List.of("a", "b"))).toString()).isEqualTo("{\"texts\":[\"a\",\"b\"]}");
        }
    }

    @Nested
    class ResponseTests {

        @Test
        void json_shouldWriteTheEmbeddingsAndTheModel() throws Exception {
            var response = new Response(List.of(new Embedding(new float[]{0.1f, 0.2f})), "google/embeddinggemma-2");

            assertThat(new ObjectMapper().writeValueAsString(response))
                    .isEqualTo("{\"embeddings\":[{\"dense\":[0.1,0.2]}],\"model\":\"google/embeddinggemma-2\"}");
        }

        @Test
        void json_shouldCarryAFloat32ValueInItsShortestForm_whichReadsBackAsTheSameFloat32AsItsDoubleForm() throws Exception {
            var written = new ObjectMapper().writeValueAsString(new Response(List.of(new Embedding(new float[]{0.1f, -0.7f})), "m"));
            var readFromDoubles = new ObjectMapper().readValue(
                    "{\"embeddings\": [{\"dense\": [0.10000000149011612, -0.699999988079071]}], \"model\": \"m\"}", Response.class);

            assertThat(written).contains("[0.1,-0.7]");
            assertThat(readFromDoubles.embeddings().getFirst().dense()).containsExactly(0.1f, -0.7f);
        }

        @Test
        void read_shouldIgnoreUnknownFields_atEveryLevel() throws Exception {
            var response = new ObjectMapper().readValue(
                    "{\"embeddings\": [{\"dense\": [0.5], \"sparse\": {}}], \"model\": \"m\", \"usage\": 3}", Response.class);

            assertThat(response.model()).isEqualTo("m");
            assertThat(response.embeddings()).singleElement().satisfies(embedding -> assertThat(embedding.dense()).containsExactly(0.5f));
        }

        @Test
        void read_shouldKeepMissingPartsNull_forTheClientToCheck() throws Exception {
            var response = new ObjectMapper().readValue("{\"embeddings\": [{}]}", Response.class);

            assertThat(response.model()).isNull();
            assertThat(response.embeddings()).singleElement().satisfies(embedding -> assertThat(embedding.dense()).isNull());
            assertThat(new ObjectMapper().readValue("{}", Response.class).embeddings()).isNull();
        }
    }
}
