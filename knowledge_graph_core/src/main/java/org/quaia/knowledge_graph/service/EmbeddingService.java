// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.core.clients.TextEmbedder;
import org.quaia.core.onnx.OnnxModels.NativeModel;
import org.quaia.core.onnx.OnnxModels.TokenizedModel;
import org.quaia.knowledge_graph.KnowledgeGraphConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.quaia.core.onnx.OnnxModels.session;

/**
 * Embeds the knowledge graph's texts in process with granite-embedding-97m-multilingual-r2, which embeds documents and queries alike
 * into 384 L2-normalised dimensions, the size of the graph's vector indexes; the vectors of recent texts are cached. Thread-safe.
 */
@Singleton
public class EmbeddingService implements TextEmbedder, AutoCloseable {
    /** The value of {@code knowledge.embedding.model}, and the identity of the vectors this service produces. */
    public static final String MODEL_NAME = "granite-embedding-97m-multilingual-r2";
    static final int DIMENSION = 384;
    private static final Logger LOG = LoggerFactory.getLogger(EmbeddingService.class);
    // The model maps a text to the same vector every time, so a cached vector never goes stale; the bound keeps it at about 15 MB.
    static final int CACHED_VECTORS = 10_000;

    private final KnowledgeGraphConfig config;
    private final TextEncoder encoder;
    private final EmbeddingModel model = new ModelAdapter();
    private final Map<String, float[]> cachedVectors = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
            return size() > CACHED_VECTORS;
        }
    });

    @Inject
    public EmbeddingService(@NotNull KnowledgeGraphConfig config) {
        requireSupportedModel(config.getKnowledgeEmbeddingModel());
        this(config, GraniteEncoder.load(config.getKnowledgeEmbeddingModelPath()));
    }

    EmbeddingService(@NotNull KnowledgeGraphConfig config, @NotNull TextEncoder encoder) {
        this.config = config;
        this.encoder = encoder;
        LOG.info("Embedding model initialized: {}", MODEL_NAME);
    }

    @Override
    public @NotNull TextEmbeddings embedDocuments(@NotNull List<String> texts) {
        return new TextEmbeddings(embedInChunks(texts), MODEL_NAME);
    }

    /** Embeds the texts like documents, since the model uses no query prompt. */
    @Override
    public @NotNull TextEmbeddings embedQueries(@NotNull List<String> texts) {
        return embedDocuments(texts);
    }

    /** Returns this service as a LangChain4j embedding model. */
    public @NotNull EmbeddingModel getModel() {
        return model;
    }

    @Override
    public void close() throws OrtException {
        encoder.close();
    }

    private static void requireSupportedModel(@Nullable String configuredModel) {
        if (!MODEL_NAME.equals(configuredModel)) {
            throw new IllegalArgumentException("Unsupported embedding model: '%s'. Valid value: %s".formatted(configuredModel, MODEL_NAME));
        }
    }

    private @NotNull List<Embedding> embedInChunks(@NotNull List<String> texts) {
        if (texts.isEmpty()) {
            return List.of();
        }
        var batchSize = config.getKnowledgeEmbeddingBatchSize();
        var allEmbeddings = new ArrayList<Embedding>(texts.size());
        for (int start = 0; start < texts.size(); start += batchSize) {
            int end = Math.min(start + batchSize, texts.size());
            texts.subList(start, end).forEach(text -> allEmbeddings.add(Embedding.from(encode(text))));
            LOG.debug("Embedded batch chunk [{}-{}) of {} total texts", start, end, texts.size());
        }
        logBatchSummary(texts.size(), batchSize);
        return List.copyOf(allEmbeddings);
    }

    private float @NotNull [] encode(@NotNull String text) {
        var cached = cachedVectors.get(text);
        if (cached != null) {
            return cached.clone();
        }
        var vector = encoder.encode(text);
        if (vector.length != DIMENSION) {
            throw new IllegalStateException("The embedding model at %s produces %d dimensions, but the graph's vector indexes need %d"
                    .formatted(config.getKnowledgeEmbeddingModelPath(), vector.length, DIMENSION));
        }
        cachedVectors.put(text, vector.clone());
        return vector;
    }

    private void logBatchSummary(int totalTexts, int batchSize) {
        LOG.info("Embedded {} texts in {} batch(es) of size {}",
                totalTexts, (int) Math.ceil((double) totalTexts / batchSize), batchSize);
    }

    /** The first-token vector of the model's output, L2-normalised, as the model card pools it. */
    static float @NotNull [] normalizedClsVector(float @NotNull [][] tokenVectors) {
        var cls = tokenVectors[0];
        double squares = 0;
        for (float value : cls) {
            squares += value * value;
        }
        var norm = (float) Math.sqrt(squares);
        var normalized = new float[cls.length];
        for (int index = 0; index < cls.length; index++) {
            normalized[index] = cls[index] / norm;
        }
        return normalized;
    }

    /** The token ids cut to at most {@code maxTokens}, keeping the closing special token, so that a long text cannot exhaust the memory. */
    static long @NotNull [] truncated(long @NotNull [] tokenIds, int maxTokens) {
        if (tokenIds.length <= maxTokens) {
            return tokenIds;
        }
        var kept = Arrays.copyOf(tokenIds, maxTokens);
        kept[maxTokens - 1] = tokenIds[tokenIds.length - 1];
        return kept;
    }

    /** Turns one text into its embedding vector. */
    @FunctionalInterface
    interface TextEncoder extends NativeModel {
        float @NotNull [] encode(@NotNull String text);

        @Override
        default void close() throws OrtException {
        }
    }

    private final class ModelAdapter implements EmbeddingModel {
        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            return Response.from(embedBatch(segments.stream().map(TextSegment::text).toList()));
        }
    }

    /**
     * Runs the model's ONNX export on the ids of its own tokenizer; the text is tokenized whole, because LangChain4j's
     * {@code OnnxEmbeddingModel} rebuilds it from byte-level BPE tokens and so changes the ids.
     */
    static final class GraniteEncoder implements TextEncoder {
        static final int MAX_TOKENS = 512;
        private final TokenizedModel<ClsRunner> model;

        private GraniteEncoder(TokenizedModel<ClsRunner> model) {
            this.model = model;
        }

        static @NotNull GraniteEncoder load(@NotNull Path directory) {
            new EmbeddingModelAssetManager(directory).ensureAssets();
            try {
                return new GraniteEncoder(TokenizedModel.load(directory, ClsRunner::open));
            } catch (IOException | OrtException e) {
                throw new IllegalStateException("Could not load the embedding model from %s".formatted(directory.toAbsolutePath()), e);
            }
        }

        @Override
        public float @NotNull [] encode(@NotNull String text) {
            var tokenIds = truncated(model.tokenIds(text), MAX_TOKENS);
            try {
                return model.runner().encode(tokenIds);
            } catch (OrtException e) {
                throw new IllegalStateException("Could not embed a text of %d tokens".formatted(tokenIds.length), e);
            }
        }

        @Override
        public void close() throws OrtException {
            model.close();
        }
    }

    private record ClsRunner(@NotNull OrtSession onnxSession) implements NativeModel {
        static @NotNull ClsRunner open(@NotNull Path directory) throws OrtException {
            return new ClsRunner(session(directory.resolve(EmbeddingModelAssetManager.MODEL_FILE)));
        }

        float @NotNull [] encode(long @NotNull [] tokenIds) throws OrtException {
            var environment = OrtEnvironment.getEnvironment();
            var attentionMask = new long[tokenIds.length];
            Arrays.fill(attentionMask, 1);
            try (var ids = OnnxTensor.createTensor(environment, new long[][]{tokenIds});
                 var mask = OnnxTensor.createTensor(environment, new long[][]{attentionMask});
                 var result = onnxSession.run(Map.of("input_ids", ids, "attention_mask", mask))) {
                return normalizedClsVector(((float[][][]) result.get(0).getValue())[0]);
            }
        }

        @Override
        public void close() throws OrtException {
            onnxSession.close();
        }
    }

    static class EmbeddingModelAssetManager {
        // The revision the build fetches too (knowledge_graph_core/pom.xml), so a downloaded and a baked model are the same files.
        static final String MODEL_BASE_URL =
                "https://huggingface.co/ibm-granite/granite-embedding-97m-multilingual-r2/resolve/835ad14087e140460703cf0fae09f97d469d65c2";
        static final String MODEL_FILE = "model.onnx";
        static final String TOKENIZER_FILE = "tokenizer.json";
        static final long MAX_ASSET_BYTES = 3L * 1024 * 1024 * 1024;
        private static final Duration READ_TIMEOUT = Duration.ofMinutes(1);
        private static final HttpCallPolicy DOWNLOADS = new HttpCallPolicy("Hugging Face", new RetryPolicy(2, 1_000, 0, 2),
                Set.of(429, 500, 502, 503, 504), true);

        private final Path targetDirectory;
        private final String modelUrl;
        private final String tokenizerUrl;
        private final long maxAssetBytes;
        private final HttpCallPolicy downloads;

        EmbeddingModelAssetManager(@NotNull Path targetDirectory) {
            this(targetDirectory, "%s/onnx/%s".formatted(MODEL_BASE_URL, MODEL_FILE), "%s/%s".formatted(MODEL_BASE_URL, TOKENIZER_FILE),
                    MAX_ASSET_BYTES, DOWNLOADS);
        }

        EmbeddingModelAssetManager(@NotNull Path targetDirectory, @NotNull String modelUrl, @NotNull String tokenizerUrl,
                                   long maxAssetBytes, @NotNull HttpCallPolicy downloads) {
            this.targetDirectory = targetDirectory;
            this.modelUrl = modelUrl;
            this.tokenizerUrl = tokenizerUrl;
            this.maxAssetBytes = maxAssetBytes;
            this.downloads = downloads;
        }

        /**
         * Ensures that {@code model.onnx} and {@code tokenizer.json} exist in the target directory, downloading a missing one from
         * Hugging Face.
         *
         * @throws IllegalStateException if the directory cannot be created or a file cannot be downloaded
         */
        void ensureAssets() {
            try {
                Files.createDirectories(targetDirectory);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create model cache directory: %s".formatted(targetDirectory), e);
            }
            downloadIfAbsent(MODEL_FILE, modelUrl);
            downloadIfAbsent(TOKENIZER_FILE, tokenizerUrl);
        }

        private void downloadIfAbsent(@NotNull String filename, @NotNull String url) {
            var destination = targetDirectory.resolve(filename);
            if (Files.exists(destination)) {
                LOG.info("Embedding model asset already cached: {}", destination);
                return;
            }
            LOG.info("Downloading embedding model asset '{}' from {} ...", filename, url);
            try {
                HttpCalls.downloadToFile(url, Map.of(), READ_TIMEOUT, maxAssetBytes, destination, downloads);
            } catch (HttpCallException e) {
                throw new IllegalStateException("Failed to download embedding model asset '%s' from %s".formatted(filename, url), e);
            }
            LOG.info("Downloaded embedding model asset '{}' to {}", filename, destination);
        }
    }
}
