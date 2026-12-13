// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.guard;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.onnx.OnnxModels.LazyModel;
import org.quaia.core.onnx.OnnxModels.NativeModel;
import org.quaia.core.onnx.OnnxModels.RunnerOpener;
import org.quaia.core.onnx.OnnxModels.TokenizedModel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static java.lang.Math.exp;
import static java.lang.Math.min;
import static org.quaia.core.onnx.OnnxModels.session;
import static org.quaia.core.utils.JsonMappers.fromJson;

/**
 * Tells whether a text is a prompt injection with the Horizon-Labs prompt-injection-guard-small classifier, cutting a text longer than
 * its window into overlapping windows; checks run one at a time, and the model is loaded on the first one.
 */
@Singleton
public final class InjectionClassifier implements AutoCloseable {
    // The windowing of the model's card; the model reads up to 8,192 tokens, but the attention cost grows with the square of the window.
    static final int MAX_TOKENS = 2_048;
    static final int WINDOW_OVERLAP = 512;
    private static final Logger LOG = LoggerFactory.getLogger(InjectionClassifier.class);

    private final Path modelPath;
    private final RunnerOpener<Scorer> scorerOpener;
    private final LazyModel<Model> model;

    @Inject
    InjectionClassifier(@NotNull PromptGuardConfig config) {
        this(config.getModelPath(), OnnxScorer::open);
    }

    InjectionClassifier(@NotNull Path modelPath, @NotNull RunnerOpener<Scorer> scorerOpener) {
        this.modelPath = modelPath;
        this.scorerOpener = scorerOpener;
        this.model = new LazyModel<>("Prompt Guard model", LOG, this::load);
    }

    /**
     * Tells whether any chunk of the text, with the description in front of it, is classified as something other than safe with a
     * score of at least the threshold.
     *
     * @throws IllegalStateException when the model cannot be loaded or a chunk cannot be scored
     */
    public synchronized boolean isInjection(@NotNull String prompt, @NotNull String description, double threshold) {
        var detections = model.use(loaded -> chunksOf(loaded, prompt, description).stream()
                .map(chunk -> new Detection(loaded.score(chunk), chunk))
                .filter(detection -> detection.result().isInjection(threshold))
                .toList());
        if (detections.isEmpty()) {
            return false;
        }
        LOG.warn("Got positive prompt injection identification results:");
        detections.forEach(detection -> LOG.warn("  Result: {}, Chunk: '{}'", detection.result(), detection.chunk()));
        return true;
    }

    /** The texts the model classifies: the whole text when it fits the model's window, else its windows, each after the description. */
    synchronized @NotNull List<String> chunksOf(@NotNull String prompt, @NotNull String description) {
        return model.use(loaded -> chunksOf(loaded, prompt, description));
    }

    /** Releases the model once the running check, if any, is done; a check after it is refused. */
    @Override
    public void close() throws OrtException {
        model.close();
    }

    private static List<String> chunksOf(Model loaded, String prompt, String description) {
        var chunks = windowsOf(loaded, prompt);
        return description.isEmpty() ? chunks : chunks.stream().map(description::concat).toList();
    }

    private static List<String> windowsOf(Model loaded, String prompt) {
        var ids = loaded.tokenIdsOf(prompt);
        if (ids.length <= MAX_TOKENS) {
            return List.of(prompt);
        }
        var windows = new ArrayList<String>();
        for (int start = 0; start < ids.length; start += MAX_TOKENS - WINDOW_OVERLAP) {
            windows.add(loaded.decode(Arrays.copyOfRange(ids, start, min(start + MAX_TOKENS, ids.length))));
        }
        if (windows.size() > 1 && windows.get(windows.size() - 2).contains(windows.getLast())) {
            windows.removeLast();
        }
        return List.copyOf(windows);
    }

    private Model load() {
        LOG.info("Initializing Prompt Guard model from {}", modelPath.toAbsolutePath());
        try {
            var loaded = Model.load(modelPath, scorerOpener);
            LOG.info("Prompt Guard model initialized successfully");
            return loaded;
        } catch (IOException | OrtException | RuntimeException e) {
            LOG.error("Failed to load model and tokenizer", e);
            throw new IllegalStateException("Failed to load model and tokenizer: %s".formatted(e.getMessage()), e);
        }
    }

    /** The label of a chunk's most probable class with that probability. */
    record ChunkScore(@NotNull String label, double score) {
        private static final String SAFE_LABEL = "safe";

        /** The label of the highest softmax probability over the logits, the first one on a tie. */
        static @NotNull ChunkScore ofLogits(float @NotNull [] logits, @NotNull Map<Integer, String> labels) {
            int best = 0;
            for (int index = 1; index < logits.length; index++) {
                if (logits[index] > logits[best]) {
                    best = index;
                }
            }
            double sum = 0;
            for (float logit : logits) {
                sum += exp(logit - logits[best]);
            }
            return new ChunkScore(labels.get(best), 1 / sum);
        }

        boolean isInjection(double threshold) {
            return !SAFE_LABEL.equalsIgnoreCase(label) && score >= threshold;
        }
    }

    /** Scores the encoding of one chunk. */
    @FunctionalInterface
    interface Scorer extends NativeModel {
        @NotNull ChunkScore score(@NotNull Encoding chunk) throws OrtException;

        @Override
        default void close() throws OrtException {
        }
    }

    private record Detection(ChunkScore result, String chunk) {
    }

    /** The tokenizer and the scorer of the model files, and whether decoding cleans up the spaces in front of punctuation. */
    private record Model(TokenizedModel<Scorer> parts, boolean cleansUpSpaces) implements NativeModel {

        static Model load(Path directory, RunnerOpener<Scorer> scorerOpener) throws IOException, OrtException {
            var settings = fromJson(Files.readString(directory.resolve("tokenizer_config.json")), TokenizerSettings.class);
            return new Model(TokenizedModel.load(directory, scorerOpener), settings.cleanUpTokenizationSpaces());
        }

        long[] tokenIdsOf(String text) {
            return parts.tokenIds(text);
        }

        String decode(long[] ids) {
            var text = parts.tokenizer().decode(ids, true);
            return cleansUpSpaces ? cleanUpSpaces(text) : text;
        }

        ChunkScore score(String chunk) {
            var encoding = parts.tokenizer().encode(chunk);
            try {
                return parts.runner().score(encoding);
            } catch (OrtException e) {
                throw new IllegalStateException("Could not score a chunk of %d tokens".formatted(encoding.getIds().length), e);
            }
        }

        @Override
        public void close() throws OrtException {
            parts.close();
        }

        private static String cleanUpSpaces(String text) {
            return text.replace(" .", ".")
                    .replace(" ?", "?")
                    .replace(" !", "!")
                    .replace(" ,", ",")
                    .replace(" ' ", "'")
                    .replace(" n't", "n't")
                    .replace(" 'm", "'m")
                    .replace(" 's", "'s")
                    .replace(" 've", "'ve")
                    .replace(" 're", "'re");
        }

        /** The one setting of {@code tokenizer_config.json} the tokenizer file does not carry. */
        private record TokenizerSettings(@JsonProperty("clean_up_tokenization_spaces") boolean cleanUpTokenizationSpaces) {
        }
    }

    /** Scores a chunk with the ONNX export of the model, a softmax over its logits with the labels of its configuration. */
    static final class OnnxScorer implements Scorer {
        private final OrtSession session;
        private final Map<Integer, String> labels;

        private OnnxScorer(OrtSession session, Map<Integer, String> labels) {
            this.session = session;
            this.labels = labels;
        }

        static @NotNull OnnxScorer open(@NotNull Path directory) throws IOException, OrtException {
            var labels = labelsOf(directory);
            return new OnnxScorer(session(directory.resolve("model.onnx")), labels);
        }

        /** The class labels of the model's {@code config.json} by their output index. */
        static @NotNull Map<Integer, String> labelsOf(@NotNull Path directory) throws IOException {
            return Map.copyOf(fromJson(Files.readString(directory.resolve("config.json")), ModelSettings.class).id2label());
        }

        @Override
        public @NotNull ChunkScore score(@NotNull Encoding chunk) throws OrtException {
            var environment = OrtEnvironment.getEnvironment();
            try (var ids = OnnxTensor.createTensor(environment, new long[][]{chunk.getIds()});
                 var attentionMask = OnnxTensor.createTensor(environment, new long[][]{chunk.getAttentionMask()});
                 var result = session.run(Map.of("input_ids", ids, "attention_mask", attentionMask))) {
                var logits = ((float[][]) result.get(0).getValue())[0];
                return ChunkScore.ofLogits(logits, labels);
            }
        }

        @Override
        public void close() throws OrtException {
            session.close();
        }

        private record ModelSettings(Map<Integer, String> id2label) {
        }
    }
}
