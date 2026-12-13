// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding;

import ai.onnxruntime.OrtException;
import org.quaia.core.onnx.OnnxModels;
import org.quaia.core.onnx.OnnxModels.RunnerOpener;
import org.quaia.embedding.TextEmbeddingModel.Encoder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;

/** Text embedding models on a character-level fixture tokenizer with a scripted encoder, for the tests that run without the model. */
public final class TestTextEmbeddingModels {
    /** A model directory whose tokenizer gives one token per character between {@code <bos>} and {@code <eos>}. */
    public static final Path MODEL_FILES = Path.of("src/test/resources/org/quaia/embedding/fixture_model");
    public static final String MODEL_NAME = "google/embeddinggemma-2";
    static final int TOKEN_BUDGET = 7_000;
    private static final String TOKENIZER_FILE = "tokenizer.json";

    private TestTextEmbeddingModels() {
    }

    /** A model whose encoder answers the token ids it receives as the vector, so that a test sees which text was encoded. */
    public static TextEmbeddingModel echoingTokenIds() {
        return echoingTokenIdsFrom(MODEL_FILES);
    }

    /** The echoing model on a directory of its own, whose load fails until the directory holds the tokenizer file. */
    public static TextEmbeddingModel echoingTokenIdsFrom(Path modelDirectory) {
        return withEncoderLoader(modelDirectory, _ -> TestTextEmbeddingModels::idsAsVector);
    }

    /** The echoing model whose load signals its start and waits until the test releases it. */
    public static TextEmbeddingModel echoingTokenIdsOnceReleased(CountDownLatch loadStarted, CountDownLatch release) {
        return withEncoderLoader(MODEL_FILES, blockingLoad(loadStarted, release, new AtomicInteger()));
    }

    /** The vector the echoing model answers for the text it encodes, the retrieval prompt included. */
    public static float[] echoedVectorOf(String encodedText) throws IOException {
        try (var tokenizer = OnnxModels.tokenizer(MODEL_FILES)) {
            return idsAsVector(tokenizer.encode(encodedText).getIds());
        }
    }

    /** Copies the tokenizer file of the pinned export into a directory, so that a model on it loads from then on. */
    public static void copyTokenizerFile(Path directory) throws IOException {
        Files.copy(MODEL_FILES.resolve(TOKENIZER_FILE), directory.resolve(TOKENIZER_FILE));
    }

    static TextEmbeddingModel withEncoderLoader(Path modelDirectory, RunnerOpener<Encoder> encoderOpener) {
        return withTokenBudget(TOKEN_BUDGET, modelDirectory, encoderOpener);
    }

    static TextEmbeddingModel withTokenBudget(int tokenBudget, Path modelDirectory, RunnerOpener<Encoder> encoderOpener) {
        return new TextEmbeddingModel(modelDirectory, MODEL_NAME, tokenBudget, encoderOpener);
    }

    /** The number of tokens the model encodes for a text, the retrieval prompt included. */
    static int tokensOf(String encodedText) throws IOException {
        try (var tokenizer = OnnxModels.tokenizer(MODEL_FILES)) {
            return tokenizer.encode(encodedText).getIds().length;
        }
    }

    /** A loader that counts its loads and holds each one until the test releases it, answering with the echoing encoder. */
    static RunnerOpener<Encoder> blockingLoad(CountDownLatch loadStarted, CountDownLatch release, AtomicInteger loads) {
        return _ -> {
            loads.incrementAndGet();
            loadStarted.countDown();
            try {
                if (!release.await(10, SECONDS)) {
                    throw new OrtException("The test did not release the load.");
                }
            } catch (InterruptedException interruption) {
                Thread.currentThread().interrupt();
                throw new OrtException("The load was interrupted.");
            }
            return TestTextEmbeddingModels::idsAsVector;
        };
    }

    static float[] idsAsVector(long[] tokenIds) {
        var vector = new float[tokenIds.length];
        for (int index = 0; index < tokenIds.length; index++) {
            vector[index] = tokenIds[index];
        }
        return vector;
    }
}
