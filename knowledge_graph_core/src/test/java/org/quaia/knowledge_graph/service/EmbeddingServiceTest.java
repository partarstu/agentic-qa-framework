// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.knowledge_graph.KnowledgeGraphConfig;
import org.quaia.knowledge_graph.service.EmbeddingService.EmbeddingModelAssetManager;
import org.quaia.knowledge_graph.service.EmbeddingService.TextEncoder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.knowledge_graph.service.EmbeddingService.DIMENSION;
import static org.quaia.knowledge_graph.service.EmbeddingService.EmbeddingModelAssetManager.MAX_ASSET_BYTES;
import static org.quaia.knowledge_graph.service.EmbeddingService.MODEL_NAME;
import static org.quaia.knowledge_graph.service.EmbeddingService.normalizedClsVector;
import static org.quaia.knowledge_graph.service.EmbeddingService.truncated;

@ExtendWith(MockitoExtension.class)
class EmbeddingServiceTest {

    @Mock
    private KnowledgeGraphConfig mockConfig;

    private final List<String> encodedTexts = new ArrayList<>();
    private final TextEncoder recordingEncoder = text -> {
        encodedTexts.add(text);
        return vectorOf(text.length());
    };

    @Test
    void constructor_shouldRefuseTheModel_whenAnotherOneIsConfigured() {
        when(mockConfig.getKnowledgeEmbeddingModel()).thenReturn("bge-small-en-v15");

        assertThatThrownBy(() -> new EmbeddingService(mockConfig))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported embedding model: 'bge-small-en-v15'. Valid value: granite-embedding-97m-multilingual-r2");
        verify(mockConfig).getKnowledgeEmbeddingModel();
    }

    @Test
    void embedDocuments_shouldEncodeEveryTextInOrder_acrossBatchesAndNameTheModel() {
        when(mockConfig.getKnowledgeEmbeddingBatchSize()).thenReturn(2);
        var service = new EmbeddingService(mockConfig, recordingEncoder);

        var embeddings = service.embedDocuments(List.of("a", "bb", "ccc"));

        assertThat(encodedTexts).containsExactly("a", "bb", "ccc");
        assertThat(embeddings.model()).isEqualTo(MODEL_NAME);
        assertThat(embeddings.embeddings()).extracting(embedding -> embedding.vector()[0]).containsExactly(1f, 2f, 3f);
    }

    @Test
    void embedQueries_shouldEmbedTheTextsLikeDocuments() {
        when(mockConfig.getKnowledgeEmbeddingBatchSize()).thenReturn(10);
        var service = new EmbeddingService(mockConfig, recordingEncoder);

        var embeddings = service.embedQueries(List.of("Log in"));

        assertThat(encodedTexts).containsExactly("Log in");
        assertThat(embeddings.model()).isEqualTo(MODEL_NAME);
        assertThat(embeddings.embeddings().getFirst().vector()).isEqualTo(vectorOf(6));
    }

    @Test
    void embedQueries_shouldEncodeARepeatedTextOnce_andReturnACopyOfItsVectorEveryTime() {
        when(mockConfig.getKnowledgeEmbeddingBatchSize()).thenReturn(10);
        var service = new EmbeddingService(mockConfig, recordingEncoder);

        var first = service.embedQueries(List.of("Log in", "Log in")).embeddings();
        first.getFirst().vector()[0] = 99f;
        var again = service.embedQueries(List.of("Log in")).embeddings();

        assertThat(encodedTexts).containsExactly("Log in");
        assertThat(first.get(1).vector()).isEqualTo(vectorOf(6));
        assertThat(again.getFirst().vector()).isEqualTo(vectorOf(6));
    }

    @Test
    void embedQueries_shouldEncodeTheLeastRecentlyUsedTextAgain_onceTheCacheIsFull() {
        when(mockConfig.getKnowledgeEmbeddingBatchSize()).thenReturn(EmbeddingService.CACHED_VECTORS);
        var service = new EmbeddingService(mockConfig, recordingEncoder);
        var texts = IntStream.range(0, EmbeddingService.CACHED_VECTORS).mapToObj("text %d"::formatted).toList();
        service.embedQueries(texts);
        service.embedQueries(List.of("text 0"));
        encodedTexts.clear();

        service.embedQueries(List.of("one more", "text 0", "text 1"));

        assertThat(encodedTexts).containsExactly("one more", "text 1");
    }

    @Test
    void embedDocuments_shouldEncodeNothing_whenThereIsNoText() {
        var service = new EmbeddingService(mockConfig, recordingEncoder);

        assertThat(service.embedDocuments(List.of()).embeddings()).isEmpty();
        assertThat(encodedTexts).isEmpty();
    }

    @Test
    void embed_shouldFail_whenTheModelGivesAnotherDimensionThanTheIndexes() {
        when(mockConfig.getKnowledgeEmbeddingBatchSize()).thenReturn(10);
        when(mockConfig.getKnowledgeEmbeddingModelPath()).thenReturn(Path.of("models", "other"));
        var service = new EmbeddingService(mockConfig, _ -> new float[768]);

        assertThatThrownBy(() -> service.embed("text"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The embedding model at %s produces 768 dimensions, but the graph's vector indexes need 384"
                        .formatted(Path.of("models", "other")));
    }

    @Test
    void getModel_shouldEmbedSegmentsThroughTheService() {
        when(mockConfig.getKnowledgeEmbeddingBatchSize()).thenReturn(10);
        var service = new EmbeddingService(mockConfig, recordingEncoder);

        var single = service.getModel().embed("abcd").content();
        var batch = service.getModel().embedAll(List.of(TextSegment.from("a"), TextSegment.from("bb"))).content();

        assertThat(single.vector()).isEqualTo(vectorOf(4));
        assertThat(batch).extracting(Embedding::vector).containsExactly(vectorOf(1), vectorOf(2));
        assertThat(encodedTexts).containsExactly("abcd", "a", "bb");
    }

    @Test
    void close_shouldReleaseTheEncoder() throws Exception {
        var encoder = mock(TextEncoder.class);
        var service = new EmbeddingService(mockConfig, encoder);

        service.close();

        verify(encoder).close();
    }

    @Test
    void normalizedClsVector_shouldTakeTheFirstTokenScaledToUnitLength() {
        var vector = normalizedClsVector(new float[][]{{3f, 4f}, {100f, 100f}});

        assertThat(vector[0]).isCloseTo(0.6f, within(1e-6f));
        assertThat(vector[1]).isCloseTo(0.8f, within(1e-6f));
    }

    @Test
    void truncated_shouldKeepTheIds_whenTheyFitTheLimit() {
        long[] ids = {1, 2, 3};

        assertThat(truncated(ids, 3)).isSameAs(ids);
    }

    @Test
    void truncated_shouldCutTheIdsToTheLimit_keepingTheClosingSpecialToken() {
        assertThat(truncated(new long[]{1, 2, 3, 4, 5, 9}, 4)).containsExactly(1, 2, 3, 9);
    }

    private static float[] vectorOf(int firstValue) {
        var vector = new float[DIMENSION];
        vector[0] = firstValue;
        return vector;
    }

    @Nested
    class EmbeddingModelAssetManagerTests {
        private static final byte[] MODEL_BYTES = "onnx-model-bytes".getBytes(StandardCharsets.UTF_8);
        private static final byte[] TOKENIZER_BYTES = "tokenizer-json-bytes".getBytes(StandardCharsets.UTF_8);

        private HttpServer server;
        private String baseUrl;

        @TempDir
        private Path targetDirectory;

        @BeforeEach
        void setUp() throws IOException {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            baseUrl = "http://localhost:%d".formatted(server.getAddress().getPort());

            // Hugging Face LFS URLs answer with a 302 redirect to their CDN; the manager must follow it.
            server.createContext("/model.onnx", exchange -> redirect(exchange, baseUrl + "/cdn/model.onnx"));
            server.createContext("/tokenizer.json", exchange -> redirect(exchange, baseUrl + "/cdn/tokenizer.json"));
            server.createContext("/cdn/model.onnx", exchange -> respondOk(exchange, MODEL_BYTES));
            server.createContext("/cdn/tokenizer.json", exchange -> respondOk(exchange, TOKENIZER_BYTES));
            server.createContext("/fail", exchange -> {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            });
            server.start();
        }

        @AfterEach
        void tearDown() {
            server.stop(0);
        }

        @Test
        void ensureAssets_followsRedirectAndWritesFinalFilesOnly() throws IOException {
            var manager = managerOf("/model.onnx", MAX_ASSET_BYTES);

            manager.ensureAssets();

            assertThat(Files.readAllBytes(targetDirectory.resolve("model.onnx"))).isEqualTo(MODEL_BYTES);
            assertThat(Files.readAllBytes(targetDirectory.resolve("tokenizer.json"))).isEqualTo(TOKENIZER_BYTES);
            try (var files = Files.list(targetDirectory)) {
                assertThat(files).containsExactlyInAnyOrder(targetDirectory.resolve("model.onnx"),
                        targetDirectory.resolve("tokenizer.json"));
            }
        }

        @Test
        void ensureAssets_shouldDownloadNothing_whenBothFilesAreThere() throws IOException {
            Files.write(targetDirectory.resolve("model.onnx"), new byte[]{1});
            Files.write(targetDirectory.resolve("tokenizer.json"), new byte[]{2});

            managerOf("/fail", MAX_ASSET_BYTES).ensureAssets();

            assertThat(targetDirectory.resolve("model.onnx")).hasBinaryContent(new byte[]{1});
            assertThat(targetDirectory.resolve("tokenizer.json")).hasBinaryContent(new byte[]{2});
        }

        @Test
        void ensureAssets_shouldFailLeavingNoFile_whenAFileIsLargerThanTheLimit() {
            var manager = managerOf("/model.onnx", MODEL_BYTES.length - 1);

            assertThatThrownBy(manager::ensureAssets).isInstanceOf(IllegalStateException.class)
                    .cause().hasMessage("Test download sent more than %d bytes for model.onnx".formatted(MODEL_BYTES.length - 1));
            assertThat(targetDirectory).isEmptyDirectory();
        }

        @Test
        void limits_shouldBeThreeGigabytesPerFile_andThePinnedRevisionOfTheModel() {
            assertThat(MAX_ASSET_BYTES).isEqualTo(3L * 1024 * 1024 * 1024);
            assertThat(EmbeddingModelAssetManager.MODEL_BASE_URL).isEqualTo("https://huggingface.co/ibm-granite/%s/resolve/%s"
                    .formatted("granite-embedding-97m-multilingual-r2", "835ad14087e140460703cf0fae09f97d469d65c2"));
        }

        @Test
        void ensureAssets_leavesNoFileWhenDownloadFails() {
            var manager = managerOf("/fail", MAX_ASSET_BYTES);

            assertThatThrownBy(manager::ensureAssets).isInstanceOf(IllegalStateException.class);

            assertThat(targetDirectory).isEmptyDirectory();
        }

        private EmbeddingModelAssetManager managerOf(String modelPath, long maxAssetBytes) {
            return new EmbeddingModelAssetManager(targetDirectory, "%s%s".formatted(baseUrl, modelPath),
                    "%s/tokenizer.json".formatted(baseUrl), maxAssetBytes,
                    HttpCallPolicy.noRetries("Test download"));
        }

        private static void redirect(HttpExchange exchange, String location) throws IOException {
            exchange.getResponseHeaders().add("Location", location);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        }

        private static void respondOk(HttpExchange exchange, byte[] body) throws IOException {
            exchange.sendResponseHeaders(200, body.length);
            try (var responseBody = exchange.getResponseBody()) {
                responseBody.write(body);
            }
        }
    }
}
