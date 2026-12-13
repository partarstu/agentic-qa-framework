// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import dev.langchain4j.data.embedding.Embedding;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.TextEmbedder;
import org.quaia.core.onnx.OnnxModels.LazyModel;
import org.quaia.core.onnx.OnnxModels.NativeModel;
import org.quaia.core.onnx.OnnxModels.RunnerOpener;
import org.quaia.core.onnx.OnnxModels.TokenizedModel;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

import static org.quaia.core.onnx.OnnxModels.session;
import static org.quaia.core.utils.CommonUtils.cancellationOf;

/**
 * Embeds texts with the text encoder of EmbeddingGemma 2, each text whole and after the retrieval prompt of its side; the model is loaded
 * once, in the background from the server's start or by the first request, and serves parallel requests within a budget of tokens
 * encoded at once, which bounds its memory. Thread-safe.
 */
@Singleton
public final class TextEmbeddingModel implements TextEmbedder, AutoCloseable {
    static final String DOCUMENT_PROMPT = "title: none | text: ";
    static final String QUERY_PROMPT = "task: search result | query: ";
    private static final Logger LOG = LoggerFactory.getLogger(TextEmbeddingModel.class);
    private final Path modelPath;
    private final String modelName;
    private final RunnerOpener<Encoder> encoderOpener;
    private final int tokenBudget;
    // Fair, so that a long text waiting for the budget is not overtaken by shorter ones for good.
    private final Semaphore runningTokens;
    private final LazyModel<TokenizedModel<Encoder>> model;

    @Inject
    TextEmbeddingModel(@NotNull EmbeddingConfig config) {
        this(config.getTextModelPath(), config.getTextModelName(), config.getTokenBudget(), OnnxEncoder::open);
    }

    TextEmbeddingModel(@NotNull Path modelPath, @NotNull String modelName, int tokenBudget, @NotNull RunnerOpener<Encoder> encoderOpener) {
        this.modelPath = modelPath;
        this.modelName = modelName;
        this.encoderOpener = encoderOpener;
        this.tokenBudget = tokenBudget;
        this.runningTokens = new Semaphore(tokenBudget, true);
        this.model = new LazyModel<>("text embedding model", LOG, this::load);
    }

    /** Starts loading the model in the background; a failed load is logged and tried again by the next request. */
    public @NotNull Future<?> startWarmUp() {
        return model.startWarmUp();
    }

    /**
     * Returns once the model is loaded, waiting for a load in progress or loading it itself.
     *
     * @throws IllegalStateException when the model cannot be loaded
     * @throws CancellationException when the model is closed or the wait is interrupted
     */
    public void awaitLoaded() {
        model.awaitLoaded();
    }

    @Override
    public @NotNull TextEmbeddings embedDocuments(@NotNull List<String> texts) {
        return embed(texts, DOCUMENT_PROMPT);
    }

    @Override
    public @NotNull TextEmbeddings embedQueries(@NotNull List<String> texts) {
        return embed(texts, QUERY_PROMPT);
    }

    /**
     * Interrupts a running warm-up and releases the model once no text is encoded on it any more; a load that ends later releases its
     * model at once.
     */
    @Override
    public void close() throws OrtException {
        model.close();
    }

    private TextEmbeddings embed(List<String> texts, String prompt) {
        return model.use(loaded -> {
            var tokenIds = texts.stream().map(text -> loaded.tokenIds(prompt.concat(text))).toList();
            checkTokenBudget(tokenIds);
            var embeddings = new ArrayList<Embedding>(tokenIds.size());
            for (var ids : tokenIds) {
                embeddings.add(Embedding.from(encodeWithinTokenBudget(loaded, ids)));
            }
            return new TextEmbeddings(List.copyOf(embeddings), modelName);
        });
    }

    private void checkTokenBudget(List<long[]> tokenIds) {
        for (int index = 0; index < tokenIds.size(); index++) {
            var tokens = tokenIds.get(index).length;
            if (tokens > tokenBudget) {
                throw new TextTooLongException("Text at index %d is %d tokens long, exceeding the limit of %d tokens."
                        .formatted(index, tokens, tokenBudget));
            }
        }
    }

    private float[] encodeWithinTokenBudget(TokenizedModel<Encoder> loaded, long[] tokenIds) {
        try {
            runningTokens.acquire(tokenIds.length);
        } catch (InterruptedException interruption) {
            Thread.currentThread().interrupt();
            throw cancellationOf("Waiting for the token budget of the text embedding model was interrupted.", interruption);
        }
        try {
            return loaded.runner().encode(tokenIds);
        } catch (OrtException failure) {
            throw new IllegalStateException("Could not embed a text of %d tokens".formatted(tokenIds.length), failure);
        } finally {
            runningTokens.release(tokenIds.length);
        }
    }

    private TokenizedModel<Encoder> load() {
        LOG.info("Loading the text embedding model from {}", modelPath.toAbsolutePath());
        TokenizedModel<Encoder> loaded;
        try {
            loaded = TokenizedModel.load(modelPath, encoderOpener);
        } catch (IOException | OrtException failure) {
            var message = "Could not load the text embedding model from %s: %s".formatted(modelPath.toAbsolutePath(), failure.getMessage());
            throw new IllegalStateException(message, failure);
        }
        LOG.info("The text embedding model is loaded.");
        return loaded;
    }

    /** Thrown when a text has more tokens than the model may encode at once, before any text of its request is encoded. */
    public static final class TextTooLongException extends IllegalArgumentException {
        TextTooLongException(String message) {
            super(message);
        }
    }

    /** Runs the model's text encoder on the token ids of one text and gives its embedding. */
    @FunctionalInterface
    interface Encoder extends NativeModel {
        float @NotNull [] encode(long @NotNull [] tokenIds) throws OrtException;

        @Override
        default void close() throws OrtException {
        }
    }

    /** Runs the text encoder of the ONNX export: the token ids with a full attention mask and no image, video or audio features. */
    static final class OnnxEncoder implements Encoder {
        private static final String MODEL_FILE = "onnx/model.onnx";
        private static final String EMBEDDING_OUTPUT = "sentence_embedding";
        private static final long[] NO_MEDIA_FEATURES_SHAPE = {0, 512};

        private final OrtSession session;

        private OnnxEncoder(OrtSession session) {
            this.session = session;
        }

        static @NotNull OnnxEncoder open(@NotNull Path directory) throws OrtException {
            return new OnnxEncoder(session(directory.resolve(MODEL_FILE)));
        }

        @Override
        public float @NotNull [] encode(long @NotNull [] tokenIds) throws OrtException {
            var environment = OrtEnvironment.getEnvironment();
            var attentionMask = new long[tokenIds.length];
            Arrays.fill(attentionMask, 1);
            try (var ids = OnnxTensor.createTensor(environment, new long[][]{tokenIds});
                 var mask = OnnxTensor.createTensor(environment, new long[][]{attentionMask});
                 var noMedia = OnnxTensor.createTensor(environment, FloatBuffer.allocate(0), NO_MEDIA_FEATURES_SHAPE)) {
                var inputs = Map.of("input_ids", ids, "attention_mask", mask,
                        "image_features", noMedia, "video_features", noMedia, "audio_features", noMedia);
                try (var result = session.run(inputs, Set.of(EMBEDDING_OUTPUT))) {
                    return ((float[][]) result.get(0).getValue())[0];
                }
            }
        }

        @Override
        public void close() throws OrtException {
            session.close();
        }
    }
}
