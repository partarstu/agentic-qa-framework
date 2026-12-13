// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.onnx;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtLoggingLevel;
import ai.onnxruntime.OrtSession;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.isCancellation;

/**
 * Opens the parts of a Hugging Face model exported to ONNX for in-process inference; a module that calls it declares {@code onnxruntime}
 * and {@code tokenizers} itself, since they are optional dependencies of this one.
 */
public final class OnnxModels {
    private static final String TOKENIZER_FILE = "tokenizer.json";

    private OnnxModels() {
    }

    /**
     * The tokenizer of the model directory's {@code tokenizer.json}, which adds the model's special tokens and neither truncates nor pads,
     * whatever the file configures.
     *
     * @throws IOException when the file is missing or cannot be read
     */
    public static @NotNull HuggingFaceTokenizer tokenizer(@NotNull Path modelDirectory) throws IOException {
        return HuggingFaceTokenizer.builder()
                .optTokenizerPath(modelDirectory.resolve(TOKENIZER_FILE))
                .optAddSpecialTokens(true)
                .optTruncation(false)
                .optPadding(false)
                .build();
    }

    /** A session on the CPU of the model file whose native runtime logs only errors. */
    public static @NotNull OrtSession session(@NotNull Path modelFile) throws OrtException {
        try (var options = new OrtSession.SessionOptions()) {
            options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR);
            return OrtEnvironment.getEnvironment().createSession(modelFile.toString(), options);
        }
    }

    /** The native parts of a loaded model, released by their owner. */
    public interface NativeModel extends AutoCloseable {
        @Override
        void close() throws OrtException;
    }

    /** Opens the native part that runs a model from the files of its directory. */
    @FunctionalInterface
    public interface RunnerOpener<R extends NativeModel> {
        @NotNull R open(@NotNull Path modelDirectory) throws IOException, OrtException;
    }

    /** A model's tokenizer with the native part that runs it, released together. */
    public record TokenizedModel<R extends NativeModel>(@NotNull HuggingFaceTokenizer tokenizer, @NotNull R runner)
            implements NativeModel {

        /**
         * Opens the tokenizer of the model directory, then its runner, and closes the tokenizer again when the runner cannot be opened.
         *
         * @throws IOException  when the tokenizer file or a file the opener reads cannot be read
         * @throws OrtException when the opener cannot open the runner
         */
        public static <R extends NativeModel> @NotNull TokenizedModel<R> load(@NotNull Path modelDirectory,
                                                                              @NotNull RunnerOpener<? extends R> opener)
                throws IOException, OrtException {
            var tokenizer = OnnxModels.tokenizer(modelDirectory);
            try {
                return new TokenizedModel<>(tokenizer, opener.open(modelDirectory));
            } catch (IOException | OrtException | RuntimeException failure) {
                tokenizer.close();
                throw failure;
            }
        }

        public long @NotNull [] tokenIds(@NotNull String text) {
            return tokenizer.encode(text).getIds();
        }

        @Override
        public void close() throws OrtException {
            tokenizer.close();
            runner.close();
        }
    }

    /**
     * A thread-safe holder of a native model loaded once, by an optional warm-up in the background or by its first use, and loaded
     * again by the next use when a load fails. Uses run in parallel, and a close releases the model after the last running one.
     */
    public static final class LazyModel<M extends NativeModel> implements AutoCloseable {
        private final String description;
        private final Logger log;
        private final Supplier<M> loader;
        private final ReentrantLock loading = new ReentrantLock();
        private final ExecutorService warmUp;
        // Written under this object's monitor, so that a load that ends after close() never publishes its model.
        private volatile @Nullable M model;
        private volatile boolean closed;
        // Guarded by this object's monitor: a model closed while it is used is released by the last of those uses.
        private int runningUses;
        private @Nullable M releasedAfterRunningUses;

        /**
         * Loads nothing yet.
         *
         * @param description names the model in messages and in the warm-up thread, e.g. {@code text embedding model}
         * @param log         the logger of the service, on which the warm-up and the release report their failures
         * @param loader      loads the model, or throws an unchecked exception that names why it cannot
         */
        public LazyModel(@NotNull String description, @NotNull Logger log, @NotNull Supplier<M> loader) {
            this.description = description;
            this.log = log;
            this.loader = loader;
            var warmUpThread = "%s-warm-up".formatted(description.replace(' ', '-'));
            this.warmUp = Executors.newSingleThreadExecutor(Thread.ofPlatform().name(warmUpThread).factory());
        }

        /** Starts loading the model in the background; a failed load is logged and tried again by the next use. */
        public @NotNull Future<?> startWarmUp() {
            return warmUp.submit(this::warmUp);
        }

        /**
         * Returns once the model is loaded, waiting for a load in progress or loading it itself.
         *
         * @throws CancellationException when the model is closed or the wait is interrupted
         */
        public void awaitLoaded() {
            loadedModel();
        }

        /**
         * Runs the work on the loaded model, loading it first when needed.
         *
         * @throws CancellationException when the model is closed or the wait for its load is interrupted
         */
        public <T> T use(@NotNull Function<? super M, ? extends T> work) {
            var loaded = startUse();
            try {
                return work.apply(loaded);
            } finally {
                endUse();
            }
        }

        /** Interrupts a running warm-up and releases the model once no use runs on it; a load that ends later releases its model. */
        @Override
        public void close() throws OrtException {
            M released;
            synchronized (this) {
                closed = true;
                released = model;
                model = null;
                if (runningUses > 0) {
                    releasedAfterRunningUses = released;
                    released = null;
                }
            }
            warmUp.shutdownNow();
            if (released != null) {
                released.close();
            }
        }

        private M startUse() {
            var loaded = loadedModel();
            synchronized (this) {
                if (closed) {
                    throw closedModel();
                }
                runningUses++;
                return loaded;
            }
        }

        private void endUse() {
            M released;
            synchronized (this) {
                runningUses--;
                if (runningUses > 0 || releasedAfterRunningUses == null) {
                    return;
                }
                released = releasedAfterRunningUses;
                releasedAfterRunningUses = null;
            }
            try {
                released.close();
            } catch (OrtException | RuntimeException failure) {
                log.warn("Could not release the closed {}.", description, failure);
            }
        }

        private void warmUp() {
            try {
                loadedModel();
            } catch (RuntimeException failure) {
                if (isCancellation(failure)) {
                    log.info("The warm-up of the {} was cancelled.", description);
                    return;
                }
                log.error("The warm-up of the {} failed.", description, failure);
            } catch (Error error) {
                log.error("The warm-up of the {} failed.", description, error);
                throw error;
            }
        }

        private M loadedModel() {
            var loaded = model;
            if (loaded != null) {
                return loaded;
            }
            try {
                loading.lockInterruptibly();
            } catch (InterruptedException interruption) {
                Thread.currentThread().interrupt();
                throw cancellationOf("Waiting for the %s was interrupted.".formatted(description), interruption);
            }
            try {
                if (closed) {
                    throw closedModel();
                }
                loaded = model;
                return loaded != null ? loaded : load();
            } finally {
                loading.unlock();
            }
        }

        private M load() {
            var loaded = loader.get();
            synchronized (this) {
                if (!closed) {
                    model = loaded;
                    return loaded;
                }
            }
            var cancellation = closedModel();
            try {
                loaded.close();
            } catch (OrtException | RuntimeException failure) {
                cancellation.addSuppressed(failure);
            }
            throw cancellation;
        }

        private CancellationException closedModel() {
            return new CancellationException("The %s is closed.".formatted(description));
        }
    }
}
