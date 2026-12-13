// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.onnx;

import ai.onnxruntime.OrtException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.quaia.core.onnx.OnnxModels.LazyModel;
import org.quaia.core.onnx.OnnxModels.NativeModel;
import org.quaia.core.onnx.OnnxModels.TokenizedModel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OnnxModelsTest {
    // A word-level tokenizer that prepends [BOS] and configures a truncation to one token and a padding to four.
    private static final String TOKENIZER = """
            {
              "version": "1.0",
              "truncation": {"direction": "Right", "max_length": 1, "strategy": "LongestFirst", "stride": 0},
              "padding": {"strategy": {"Fixed": 4}, "direction": "Right", "pad_to_multiple_of": null, "pad_id": 0,
                          "pad_type_id": 0, "pad_token": "[UNK]"},
              "added_tokens": [{"id": 3, "content": "[BOS]", "single_word": false, "lstrip": false, "rstrip": false,
                                "normalized": false, "special": true}],
              "normalizer": null,
              "pre_tokenizer": {"type": "Whitespace"},
              "post_processor": {
                "type": "TemplateProcessing",
                "single": [{"SpecialToken": {"id": "[BOS]", "type_id": 0}}, {"Sequence": {"id": "A", "type_id": 0}}],
                "pair": [{"SpecialToken": {"id": "[BOS]", "type_id": 0}}, {"Sequence": {"id": "A", "type_id": 0}},
                         {"Sequence": {"id": "B", "type_id": 1}}],
                "special_tokens": {"[BOS]": {"id": "[BOS]", "ids": [3], "tokens": ["[BOS]"]}}
              },
              "decoder": null,
              "model": {"type": "WordLevel", "vocab": {"[UNK]": 0, "hello": 1, "world": 2, "[BOS]": 3}, "unk_token": "[UNK]"}
            }
            """;

    @Test
    void tokenizer_shouldAddTheSpecialTokens_andNeitherTruncateNorPad_whateverTheFileConfigures(@TempDir Path modelDirectory)
            throws Exception {
        Files.writeString(modelDirectory.resolve("tokenizer.json"), TOKENIZER);

        try (var tokenizer = OnnxModels.tokenizer(modelDirectory)) {
            assertThat(tokenizer.encode("hello world hello").getIds()).containsExactly(3, 1, 2, 1);
        }
    }

    @Test
    void tokenizer_shouldFail_whenTheDirectoryHoldsNoTokenizerFile(@TempDir Path modelDirectory) {
        assertThatThrownBy(() -> OnnxModels.tokenizer(modelDirectory)).isInstanceOf(IOException.class);
    }

    @Test
    void session_shouldFail_whenTheModelFileIsMissing(@TempDir Path modelDirectory) {
        assertThatThrownBy(() -> OnnxModels.session(modelDirectory.resolve("model.onnx"))).isInstanceOf(OrtException.class);
    }

    @Nested
    class TokenizedModelTests {
        private final AtomicInteger runnerCloses = new AtomicInteger();
        private final NativeModel runner = runnerCloses::incrementAndGet;

        @Test
        void load_shouldOpenTheRunnerOnTheModelDirectory_andTokenizeWithItsTokenizer(@TempDir Path modelDirectory) throws Exception {
            Files.writeString(modelDirectory.resolve("tokenizer.json"), TOKENIZER);
            var openedOn = new AtomicReference<Path>();

            try (var model = TokenizedModel.load(modelDirectory, directory -> {
                openedOn.set(directory);
                return runner;
            })) {
                assertThat(openedOn).hasValue(modelDirectory);
                assertThat(model.runner()).isSameAs(runner);
                assertThat(model.tokenIds("hello world")).containsExactly(3, 1, 2);
            }
        }

        @Test
        void load_shouldPassAFailureOfTheOpenerUnchanged(@TempDir Path modelDirectory) throws Exception {
            Files.writeString(modelDirectory.resolve("tokenizer.json"), TOKENIZER);
            var failure = new OrtException("no session");

            assertThatThrownBy(() -> TokenizedModel.load(modelDirectory, _ -> {
                throw failure;
            })).isSameAs(failure);
        }

        @Test
        void load_shouldNotOpenTheRunner_whenTheTokenizerFileIsMissing(@TempDir Path modelDirectory) {
            var opens = new AtomicInteger();

            assertThatThrownBy(() -> TokenizedModel.load(modelDirectory, _ -> {
                opens.incrementAndGet();
                return runner;
            })).isInstanceOf(IOException.class);
            assertThat(opens).hasValue(0);
        }

        @Test
        void close_shouldReleaseTheRunner(@TempDir Path modelDirectory) throws Exception {
            Files.writeString(modelDirectory.resolve("tokenizer.json"), TOKENIZER);

            TokenizedModel.load(modelDirectory, _ -> runner).close();

            assertThat(runnerCloses).hasValue(1);
        }
    }

    @Nested
    @Timeout(10)
    class LazyModelTests {
        private static final String DESCRIPTION = "probe model";

        private final Logger serviceLogger = (Logger) LoggerFactory.getLogger("org.quaia.core.onnx.probe");
        private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
        private final AtomicInteger loads = new AtomicInteger();

        @BeforeEach
        void captureLogs() {
            logged.start();
            serviceLogger.addAppender(logged);
        }

        @AfterEach
        void detach() {
            serviceLogger.detachAppender(logged);
        }

        @Test
        void use_shouldLoadTheModelOnce_andShareItBetweenTheWarmUpAndEveryUse() throws Exception {
            var model = new ProbeModel();
            try (var lazyModel = lazyModel(() -> model)) {
                lazyModel.startWarmUp().get(5, SECONDS);

                assertThat(lazyModel.<ProbeModel>use(loaded -> loaded)).isSameAs(model);
                lazyModel.awaitLoaded();
                assertThat(lazyModel.<ProbeModel>use(loaded -> loaded)).isSameAs(model);
            }
            assertThat(loads).hasValue(1);
        }

        @Test
        void use_shouldWaitForALoadInProgress_insteadOfLoadingASecondTime() throws Exception {
            var loading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var model = new ProbeModel();
            try (var lazyModel = lazyModel(() -> {
                loading.countDown();
                awaitUninterruptibly(release);
                return model;
            }); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var warmUp = lazyModel.startWarmUp();
                loading.await();
                var use = executor.submit(() -> lazyModel.use(loaded -> loaded));
                release.countDown();

                assertThat(use.get(5, SECONDS)).isSameAs(model);
                warmUp.get(5, SECONDS);
            }
            assertThat(loads).hasValue(1);
        }

        @Test
        void use_shouldLoadAgain_whenTheLoadBeforeFailed() throws Exception {
            var model = new ProbeModel();
            var failure = new IllegalStateException("model files missing");
            try (var lazyModel = lazyModel(() -> {
                if (loads.get() == 1) {
                    throw failure;
                }
                return model;
            })) {
                assertThatThrownBy(() -> lazyModel.use(loaded -> loaded)).isSameAs(failure);
                assertThat(lazyModel.<ProbeModel>use(loaded -> loaded)).isSameAs(model);
            }
            assertThat(loads).hasValue(2);
        }

        @Test
        void startWarmUp_shouldLogAFailedLoad_andLeaveTheNextUseToLoadAgain() throws Exception {
            var model = new ProbeModel();
            try (var lazyModel = lazyModel(() -> {
                if (loads.get() == 1) {
                    throw new IllegalStateException("model files missing");
                }
                return model;
            })) {
                lazyModel.startWarmUp().get(5, SECONDS);

                assertThat(lazyModel.<ProbeModel>use(loaded -> loaded)).isSameAs(model);
            }
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).isEqualTo("The warm-up of the probe model failed.");
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("model files missing");
            });
        }

        @Test
        void startWarmUp_shouldLogAndRethrowAnErrorOfTheLoad() throws Exception {
            try (var lazyModel = lazyModel(() -> {
                throw new LinkageError("native library missing");
            })) {
                var warmUp = lazyModel.startWarmUp();

                assertThatThrownBy(() -> warmUp.get(5, SECONDS)).isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOf(LinkageError.class).hasMessage("native library missing");
            }
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).isEqualTo("The warm-up of the probe model failed.");
            });
        }

        @Test
        void close_shouldInterruptARunningWarmUp_andLogItsCancellationBelowError() throws Exception {
            var loading = new CountDownLatch(1);
            var lazyModel = lazyModel(() -> {
                loading.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException interruption) {
                    throw new CancellationException("The load was interrupted.");
                }
                return new ProbeModel();
            });
            var warmUp = lazyModel.startWarmUp();
            loading.await();

            lazyModel.close();
            warmUp.get(5, SECONDS);

            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.INFO);
                assertThat(event.getFormattedMessage()).isEqualTo("The warm-up of the probe model was cancelled.");
            });
        }

        @Test
        void close_shouldReleaseTheModelOnlyAfterTheLastRunningUse() throws Exception {
            var model = new ProbeModel();
            var using = new CountDownLatch(1);
            var finish = new CountDownLatch(1);
            var lazyModel = lazyModel(() -> model);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var use = executor.submit(() -> lazyModel.use(loaded -> {
                    using.countDown();
                    awaitUninterruptibly(finish);
                    return loaded.closes.get();
                }));
                using.await();

                lazyModel.close();
                var closesWhileUsed = model.closes.get();
                finish.countDown();

                assertThat(closesWhileUsed).isZero();
                assertThat(use.get(5, SECONDS)).isZero();
            }
            assertThat(model.closes).hasValue(1);
        }

        @Test
        void endOfTheLastUse_shouldLogAFailedRelease_withoutFailingTheUse() throws Exception {
            var model = new ProbeModel(new OrtException("release failed"));
            var lazyModel = lazyModel(() -> model);

            var result = lazyModel.use(loaded -> {
                closeQuietly(lazyModel);
                return "embedded";
            });

            assertThat(result).isEqualTo("embedded");
            assertThat(model.closes).hasValue(1);
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo("Could not release the closed probe model.");
            });
        }

        @Test
        void use_shouldBeRefused_onceTheModelIsClosed_andAClosedModelIsReleasedOnce() throws Exception {
            var model = new ProbeModel();
            var lazyModel = lazyModel(() -> model);
            lazyModel.awaitLoaded();

            lazyModel.close();
            lazyModel.close();

            assertThatThrownBy(() -> lazyModel.use(loaded -> loaded)).isInstanceOf(CancellationException.class)
                    .hasMessage("The probe model is closed.");
            assertThatThrownBy(lazyModel::awaitLoaded).isInstanceOf(CancellationException.class);
            assertThat(model.closes).hasValue(1);
            assertThat(loads).hasValue(1);
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void use_shouldReleaseAModelWhoseLoadEndsAfterTheClose_andCarryAFailedReleaseInItsCancellation(boolean failsToRelease)
                throws Exception {
            var model = failsToRelease ? new ProbeModel(new OrtException("release failed")) : new ProbeModel();
            var loading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var lazyModel = lazyModel(() -> {
                loading.countDown();
                awaitUninterruptibly(release);
                return model;
            });
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var use = executor.submit(() -> lazyModel.use(loaded -> loaded));
                loading.await();
                lazyModel.close();
                release.countDown();

                assertThatThrownBy(() -> use.get(5, SECONDS)).cause().isInstanceOfSatisfying(CancellationException.class, cancellation -> {
                    assertThat(cancellation).hasMessage("The probe model is closed.");
                    assertThat(cancellation.getSuppressed()).hasSize(failsToRelease ? 1 : 0);
                });
            }
            assertThat(model.closes).hasValue(1);
        }

        @Test
        void awaitLoaded_shouldThrowACancellation_andKeepTheInterrupt_whenItsWaitIsInterrupted() throws Exception {
            var loading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try (var lazyModel = lazyModel(() -> {
                loading.countDown();
                awaitUninterruptibly(release);
                return new ProbeModel();
            })) {
                var warmUp = lazyModel.startWarmUp();
                loading.await();
                var outcome = new AtomicReference<Throwable>();
                var interrupted = new AtomicBoolean();
                var waiter = Thread.ofPlatform().start(() -> {
                    try {
                        lazyModel.awaitLoaded();
                    } catch (CancellationException cancellation) {
                        outcome.set(cancellation);
                        interrupted.set(Thread.currentThread().isInterrupted());
                    }
                });
                while (waiter.getState() != Thread.State.WAITING) {
                    Thread.onSpinWait();
                }

                waiter.interrupt();
                waiter.join();
                release.countDown();
                warmUp.get(5, SECONDS);

                assertThat(outcome.get()).isInstanceOf(CancellationException.class)
                        .hasMessage("Waiting for the probe model was interrupted.").hasCauseInstanceOf(InterruptedException.class);
                assertThat(interrupted).isTrue();
            }
        }

        private LazyModel<ProbeModel> lazyModel(Supplier<ProbeModel> loader) {
            return new LazyModel<>(DESCRIPTION, serviceLogger, () -> {
                loads.incrementAndGet();
                return loader.get();
            });
        }

        private static void closeQuietly(LazyModel<ProbeModel> lazyModel) {
            try {
                lazyModel.close();
            } catch (OrtException e) {
                throw new AssertionError(e);
            }
        }

        private static void awaitUninterruptibly(CountDownLatch latch) {
            var interrupted = false;
            while (true) {
                try {
                    latch.await();
                    break;
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private static final class ProbeModel implements NativeModel {
            private final AtomicInteger closes = new AtomicInteger();
            private final @Nullable OrtException releaseFailure;

            ProbeModel() {
                this(null);
            }

            ProbeModel(@Nullable OrtException releaseFailure) {
                this.releaseFailure = releaseFailure;
            }

            @Override
            public void close() throws OrtException {
                closes.incrementAndGet();
                if (releaseFailure != null) {
                    throw releaseFailure;
                }
            }
        }
    }
}
