// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding;

import ai.onnxruntime.OrtException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.langchain4j.data.embedding.Embedding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.quaia.core.onnx.OnnxModels;
import org.quaia.core.onnx.OnnxModels.RunnerOpener;
import org.quaia.embedding.TextEmbeddingModel.Encoder;
import org.quaia.embedding.TextEmbeddingModel.TextTooLongException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.embedding.TextEmbeddingModel.DOCUMENT_PROMPT;
import static org.quaia.embedding.TextEmbeddingModel.QUERY_PROMPT;
import static org.quaia.embedding.TestTextEmbeddingModels.MODEL_FILES;
import static org.quaia.embedding.TestTextEmbeddingModels.TOKEN_BUDGET;
import static org.quaia.embedding.TestTextEmbeddingModels.blockingLoad;
import static org.quaia.embedding.TestTextEmbeddingModels.copyTokenizerFile;
import static org.quaia.embedding.TestTextEmbeddingModels.echoedVectorOf;
import static org.quaia.embedding.TestTextEmbeddingModels.echoingTokenIds;
import static org.quaia.embedding.TestTextEmbeddingModels.idsAsVector;
import static org.quaia.embedding.TestTextEmbeddingModels.tokensOf;
import static org.quaia.embedding.TestTextEmbeddingModels.withEncoderLoader;
import static org.quaia.embedding.TestTextEmbeddingModels.withTokenBudget;

@Timeout(30)
class TextEmbeddingModelTest {
    private static final String LOAD_FAILURE = "Could not load the text embedding model from ";
    private static final String WARM_UP_FAILURE = "The warm-up of the text embedding model failed.";

    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger modelLogger = (Logger) LoggerFactory.getLogger(TextEmbeddingModel.class);
    private final AtomicInteger loads = new AtomicInteger();
    private final CountDownLatch loadStarted = new CountDownLatch(1);
    private final CountDownLatch loadReleased = new CountDownLatch(1);
    private TextEmbeddingModel model;

    @BeforeEach
    void captureLogs() {
        logged.start();
        modelLogger.addAppender(logged);
    }

    @AfterEach
    void close() throws Exception {
        modelLogger.detachAppender(logged);
        if (model != null) {
            model.close();
        }
    }

    @Test
    void awaitLoaded_shouldLoadTheModel_whenNoWarmUpRan() {
        model = withEncoderLoader(MODEL_FILES, countingLoads(TestTextEmbeddingModels::idsAsVector));

        model.awaitLoaded();

        assertThat(loads).hasValue(1);
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage).contains(
                "Loading the text embedding model from %s".formatted(MODEL_FILES.toAbsolutePath()), "The text embedding model is loaded.");
    }

    @Test
    void awaitLoaded_shouldWaitForTheRunningWarmUp_andShareItsLoad() throws Exception {
        model = withEncoderLoader(MODEL_FILES, blockingLoad(loadStarted, loadReleased, loads));
        var warmUp = model.startWarmUp();
        loadStarted.await();
        var request = waitingForTheModel();

        loadReleased.countDown();

        request.get(10, SECONDS);
        warmUp.get(10, SECONDS);
        assertThat(loads).hasValue(1);
    }

    @Test
    void startWarmUp_shouldNotLoadAgain_whenTheModelIsLoaded() throws Exception {
        model = withEncoderLoader(MODEL_FILES, countingLoads(TestTextEmbeddingModels::idsAsVector));
        model.awaitLoaded();

        model.startWarmUp().get(10, SECONDS);
        model.embedDocuments(List.of("a"));

        assertThat(loads).hasValue(1);
    }

    @Test
    void startWarmUp_shouldLogAFailedLoad_andLeaveTheNextRequestToLoadAgain(@TempDir Path modelDirectory) throws Exception {
        model = withEncoderLoader(modelDirectory, countingLoads(TestTextEmbeddingModels::idsAsVector));

        model.startWarmUp().get(10, SECONDS);
        copyTokenizerFile(modelDirectory);
        var embedded = model.embedDocuments(List.of("a"));

        assertThat(loads).hasValue(1);
        assertThat(embedded.embeddings()).singleElement().extracting(Embedding::vector).isEqualTo(echoedVectorOf("title: none | text: a"));
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo(WARM_UP_FAILURE);
            assertThat(event.getThrowableProxy().getMessage()).startsWith(loadFailureOf(modelDirectory));
        });
    }

    @Test
    void awaitLoaded_shouldFailEveryTime_untilTheModelFilesAreThere(@TempDir Path modelDirectory) throws Exception {
        model = withEncoderLoader(modelDirectory, countingLoads(TestTextEmbeddingModels::idsAsVector));

        assertThatThrownBy(model::awaitLoaded).isInstanceOf(IllegalStateException.class).hasMessageStartingWith(LOAD_FAILURE);
        assertThatThrownBy(model::awaitLoaded).isInstanceOf(IllegalStateException.class).hasMessageStartingWith(LOAD_FAILURE);
        copyTokenizerFile(modelDirectory);
        model.awaitLoaded();

        assertThat(loads).hasValue(1);
    }

    @Test
    void awaitLoaded_shouldFail_whenTheModelDirectoryIsMissing(@TempDir Path parent) {
        var missing = parent.resolve("missing");
        model = withEncoderLoader(missing, countingLoads(TestTextEmbeddingModels::idsAsVector));

        assertThatThrownBy(model::awaitLoaded)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(loadFailureOf(missing));
        assertThat(loads).hasValue(0);
    }

    @Test
    void awaitLoaded_shouldPassAFailureOfTheEncoderLoaderUnchanged() {
        model = withEncoderLoader(MODEL_FILES, _ -> {
            throw new IllegalArgumentException("scripted loader failure");
        });

        assertThatThrownBy(model::awaitLoaded).isInstanceOf(IllegalArgumentException.class).hasMessage("scripted loader failure");
    }

    @Test
    void constructor_shouldLoadTheOnnxModelOfTheConfiguredDirectory(@TempDir Path modelDirectory) throws Exception {
        copyTokenizerFile(modelDirectory);
        model = new TextEmbeddingModel(new EmbeddingConfig(environment(Map.of("EMBEDDING_TEXT_MODEL_PATH", modelDirectory.toString()))));

        assertThatThrownBy(model::awaitLoaded)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(loadFailureOf(modelDirectory))
                .hasCauseInstanceOf(OrtException.class);
    }

    @Test
    void constructor_shouldEmbedWithTheOnnxEncoderOfTheConfiguredDirectory_underTheConfiguredModelName(@TempDir Path modelDirectory)
            throws Exception {
        copyEchoModelFiles(modelDirectory);
        model = new TextEmbeddingModel(new EmbeddingConfig(environment(Map.of("EMBEDDING_TEXT_MODEL_PATH", modelDirectory.toString(),
                "EMBEDDING_TEXT_MODEL", "custom/embedding-model"))));

        var embedded = model.embedQueries(List.of("hello", ""));

        assertThat(embedded.model()).isEqualTo("custom/embedding-model");
        assertThat(embedded.embeddings()).extracting(Embedding::vector)
                .containsExactly(echoedVectorOf(QUERY_PROMPT.concat("hello")), echoedVectorOf(QUERY_PROMPT));
    }

    @Test
    void constructor_shouldRefuseATextOverTheConfiguredTokenBudget(@TempDir Path modelDirectory) throws Exception {
        copyEchoModelFiles(modelDirectory);
        var budget = tokensOf(QUERY_PROMPT.concat("hello"));
        model = new TextEmbeddingModel(new EmbeddingConfig(environment(Map.of("EMBEDDING_TEXT_MODEL_PATH", modelDirectory.toString(),
                "EMBEDDING_TOKEN_BUDGET", String.valueOf(budget)))));

        assertThat(model.embedQueries(List.of("hello")).embeddings()).hasSize(1);
        assertThatThrownBy(() -> model.embedQueries(List.of("hello world")))
                .isInstanceOf(TextTooLongException.class)
                .hasMessage("Text at index 0 is %d tokens long, exceeding the limit of %d tokens."
                        .formatted(tokensOf(QUERY_PROMPT.concat("hello world")), budget));
    }

    @Test
    void embed_shouldRefuseATextOverTheTokenBudget_beforeEncodingAnyTextOfItsRequest() throws Exception {
        var budget = tokensOf(DOCUMENT_PROMPT.concat("short"));
        var longer = "a much longer text";
        var encodes = new AtomicInteger();
        model = withTokenBudget(budget, MODEL_FILES, _ -> tokenIds -> {
            encodes.incrementAndGet();
            return idsAsVector(tokenIds);
        });

        assertThatThrownBy(() -> model.embedDocuments(List.of("short", longer)))
                .isInstanceOf(TextTooLongException.class)
                .hasMessage("Text at index 1 is %d tokens long, exceeding the limit of %d tokens."
                        .formatted(tokensOf(DOCUMENT_PROMPT.concat(longer)), budget));
        assertThat(encodes).hasValue(0);
    }

    @Test
    void embed_shouldEncodeATextOfExactlyTheTokenBudget() throws Exception {
        model = withTokenBudget(tokensOf(DOCUMENT_PROMPT.concat("short")), MODEL_FILES, _ -> TestTextEmbeddingModels::idsAsVector);

        var vector = model.embedDocuments(List.of("short")).embeddings().getFirst().vector();

        assertThat(vector).isEqualTo(echoedVectorOf(DOCUMENT_PROMPT.concat("short")));
    }

    @Test
    void embed_shouldEncodeTextsWhoseTokensTogetherExceedTheBudget_oneAfterTheOther() throws Exception {
        var encoding = new CountDownLatch(1);
        var encodeReleased = new CountDownLatch(1);
        var encodes = new AtomicInteger();
        model = withTokenBudget(tokensOf(DOCUMENT_PROMPT.concat("first")), MODEL_FILES, _ -> tokenIds -> {
            if (encodes.incrementAndGet() == 1) {
                encoding.countDown();
                awaitUninterruptibly(encodeReleased);
            }
            return idsAsVector(tokenIds);
        });
        var first = new FutureTask<>(() -> model.embedDocuments(List.of("first")));
        var second = new FutureTask<>(() -> model.embedDocuments(List.of("first")));
        Thread.ofVirtual().start(first);
        assertThat(encoding.await(10, SECONDS)).isTrue();

        awaitParked(Thread.ofVirtual().start(second));
        var encodesWhileTheFirstRuns = encodes.get();
        encodeReleased.countDown();

        assertThat(encodesWhileTheFirstRuns).isEqualTo(1);
        assertThat(first.get(10, SECONDS).embeddings()).hasSize(1);
        assertThat(second.get(10, SECONDS).embeddings()).hasSize(1);
        assertThat(encodes).hasValue(2);
    }

    @Test
    void embed_shouldReturnTheTokensToTheBudget_whenTheEncoderFails() throws Exception {
        var encodes = new AtomicInteger();
        model = withTokenBudget(tokensOf(DOCUMENT_PROMPT.concat("a")), MODEL_FILES, _ -> tokenIds -> {
            if (encodes.incrementAndGet() == 1) {
                throw new OrtException("scripted encoder failure");
            }
            return idsAsVector(tokenIds);
        });
        assertThatThrownBy(() -> model.embedDocuments(List.of("a"))).isInstanceOf(IllegalStateException.class);

        var embedded = model.embedDocuments(List.of("a"));

        assertThat(embedded.embeddings()).hasSize(1);
    }

    @Test
    void embed_shouldReturnTheTokensToTheBudget_andPassTheError_whenTheEncoderThrowsAnError() throws Exception {
        var encodes = new AtomicInteger();
        var error = new OutOfMemoryError("scripted native allocation failure");
        model = withTokenBudget(tokensOf(DOCUMENT_PROMPT.concat("a")), MODEL_FILES, _ -> tokenIds -> {
            if (encodes.incrementAndGet() == 1) {
                throw error;
            }
            return idsAsVector(tokenIds);
        });
        assertThatThrownBy(() -> model.embedDocuments(List.of("a"))).isSameAs(error);

        var embedded = model.embedDocuments(List.of("a"));

        assertThat(embedded.embeddings()).hasSize(1);
    }

    @Test
    void embed_shouldLetAWaitingLongTextGoBeforeAShortTextThatArrivesAfterIt() throws Exception {
        var shortText = "short";
        var longText = "a much longer text than the short one, of many words";
        var budget = tokensOf(DOCUMENT_PROMPT.concat(longText));
        assertThat(budget).isGreaterThanOrEqualTo(2 * tokensOf(DOCUMENT_PROMPT.concat(shortText)));
        var encodedTokenCounts = new CopyOnWriteArrayList<Integer>();
        var encoding = new CountDownLatch(1);
        var encodeReleased = new CountDownLatch(1);
        model = withTokenBudget(budget, MODEL_FILES, _ -> tokenIds -> {
            encodedTokenCounts.add(tokenIds.length);
            if (encodedTokenCounts.size() == 1) {
                encoding.countDown();
                awaitUninterruptibly(encodeReleased);
            }
            return idsAsVector(tokenIds);
        });
        var running = new FutureTask<>(() -> model.embedDocuments(List.of(shortText)));
        var waitingLong = new FutureTask<>(() -> model.embedDocuments(List.of(longText)));
        var laterShort = new FutureTask<>(() -> model.embedDocuments(List.of(shortText)));
        Thread.ofVirtual().start(running);
        assertThat(encoding.await(10, SECONDS)).isTrue();
        awaitParked(Thread.ofVirtual().start(waitingLong));

        awaitParked(Thread.ofVirtual().start(laterShort));
        encodeReleased.countDown();

        assertThat(running.get(10, SECONDS).embeddings()).hasSize(1);
        assertThat(waitingLong.get(10, SECONDS).embeddings()).hasSize(1);
        assertThat(laterShort.get(10, SECONDS).embeddings()).hasSize(1);
        var shortTokens = tokensOf(DOCUMENT_PROMPT.concat(shortText));
        assertThat(encodedTokenCounts).containsExactly(shortTokens, budget, shortTokens);
    }

    @Test
    void embed_shouldThrowACancellation_andKeepTheInterrupt_whenItsWaitForTheTokenBudgetIsInterrupted() throws Exception {
        var encoding = new CountDownLatch(1);
        var encodeReleased = new CountDownLatch(1);
        model = withTokenBudget(tokensOf(DOCUMENT_PROMPT.concat("a")), MODEL_FILES, _ -> tokenIds -> {
            encoding.countDown();
            awaitUninterruptibly(encodeReleased);
            return idsAsVector(tokenIds);
        });
        var first = new FutureTask<>(() -> model.embedDocuments(List.of("a")));
        Thread.ofVirtual().start(first);
        assertThat(encoding.await(10, SECONDS)).isTrue();
        var stillInterrupted = new AtomicBoolean();
        var waiting = new FutureTask<Void>(() -> {
            try {
                model.embedDocuments(List.of("a"));
            } finally {
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            }
            return null;
        });
        var thread = Thread.ofVirtual().start(waiting);
        awaitParked(thread);

        thread.interrupt();

        assertThatThrownBy(() -> waiting.get(10, SECONDS)).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(CancellationException.class).hasCauseInstanceOf(InterruptedException.class);
        assertThat(stillInterrupted).isTrue();
        encodeReleased.countDown();
        assertThat(first.get(10, SECONDS).embeddings()).hasSize(1);
    }

    @Test
    void startWarmUp_shouldLogAndRethrowAnErrorOfTheLoad_whichTheWaitingRequestGetsToo() throws Exception {
        model = withEncoderLoader(MODEL_FILES, directory -> {
            blockingLoad(loadStarted, loadReleased, loads).open(directory);
            throw new LinkageError("scripted error");
        });
        var warmUp = model.startWarmUp();
        loadStarted.await();
        var request = waitingForTheModel();

        loadReleased.countDown();

        assertThatThrownBy(() -> warmUp.get(10, SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(LinkageError.class);
        assertThatThrownBy(() -> request.get(10, SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(LinkageError.class);
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo(WARM_UP_FAILURE);
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(LinkageError.class.getName());
        });
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DOCUMENT | 'title: none | text: '
            QUERY    | 'task: search result | query: '
            """)
    void embed_shouldEncodeEachTextAfterThePromptOfItsSide_inTheOrderOfTheTexts(String side, String prompt) throws Exception {
        model = echoingTokenIds();
        var texts = List.of("first text", "Zweiter Text …");

        var embedded = side.equals("QUERY") ? model.embedQueries(texts) : model.embedDocuments(texts);

        assertThat(embedded.embeddings()).extracting(Embedding::vector)
                .containsExactly(echoedVectorOf(prompt.concat(texts.get(0))), echoedVectorOf(prompt.concat(texts.get(1))));
        assertThat(embedded.model()).isEqualTo(TestTextEmbeddingModels.MODEL_NAME);
    }

    @Test
    void embed_shouldEncodeALongTextWhole_withTheModelsSpecialTokens() throws Exception {
        model = echoingTokenIds();
        var text = "ab ".repeat(1_500);

        var vector = model.embedDocuments(List.of(text)).embeddings().getFirst().vector();

        try (var tokenizer = OnnxModels.tokenizer(MODEL_FILES)) {
            var encoding = tokenizer.encode(TextEmbeddingModel.DOCUMENT_PROMPT.concat(text));
            assertThat(vector).hasSizeGreaterThan(3_000).isEqualTo(idsAsVector(encoding.getIds()));
            assertThat(encoding.getTokens()).startsWith("<bos>").endsWith("<eos>");
        }
    }

    @Test
    void embed_shouldNameTheConfiguredModel() {
        model = new TextEmbeddingModel(MODEL_FILES, "custom/embedding-model", TOKEN_BUDGET, _ -> TestTextEmbeddingModels::idsAsVector);

        assertThat(model.embedQueries(List.of("a")).model()).isEqualTo("custom/embedding-model");
    }

    @Test
    void embed_shouldNameTheTokenCount_whenTheEncoderFails() {
        model = withEncoderLoader(MODEL_FILES, _ -> _ -> {
            throw new OrtException("scripted encoder failure");
        });

        assertThatThrownBy(() -> model.embedDocuments(List.of("a")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageMatching("Could not embed a text of \\d+ tokens")
                .hasCauseInstanceOf(OrtException.class);
    }

    @Test
    void embed_shouldRunParallelRequestsAtTheSameTime() throws Exception {
        var bothEncoding = new CountDownLatch(2);
        model = withEncoderLoader(MODEL_FILES, _ -> tokenIds -> {
            bothEncoding.countDown();
            if (!awaitQuietly(bothEncoding)) {
                throw new OrtException("the other request did not encode at the same time");
            }
            return idsAsVector(tokenIds);
        });
        var first = new FutureTask<>(() -> model.embedDocuments(List.of("a")));
        var second = new FutureTask<>(() -> model.embedQueries(List.of("b")));

        Thread.ofVirtual().start(first);
        Thread.ofVirtual().start(second);

        assertThat(first.get(20, SECONDS).embeddings()).hasSize(1);
        assertThat(second.get(20, SECONDS).embeddings()).hasSize(1);
    }

    @Test
    void close_shouldInterruptTheWarmUp_releaseTheModelItLoadsAfterwards_andCancelTheWaitingRequest() throws Exception {
        var interrupted = new AtomicBoolean();
        var released = new AtomicBoolean();
        model = withEncoderLoader(MODEL_FILES, _ -> {
            loadStarted.countDown();
            interrupted.set(!awaitUninterruptibly(loadReleased));
            return new ClosableEncoder(released);
        });
        var warmUp = model.startWarmUp();
        loadStarted.await();
        var request = waitingForTheModel();

        model.close();
        loadReleased.countDown();

        warmUp.get(10, SECONDS);
        assertThatThrownBy(() -> request.get(10, SECONDS)).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(CancellationException.class);
        assertThat(interrupted).isTrue();
        assertThat(released).isTrue();
        assertThat(logged.list).noneMatch(event -> event.getLevel() == Level.ERROR);
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                .contains("The warm-up of the text embedding model was cancelled.");
    }

    @Test
    void awaitLoaded_shouldCarryAFailedReleaseInItsCancellation_whenTheModelIsClosedDuringItsLoad() throws Exception {
        model = withEncoderLoader(MODEL_FILES, directory -> {
            blockingLoad(loadStarted, loadReleased, loads).open(directory);
            return new Encoder() {
                @Override
                public float[] encode(long[] tokenIds) {
                    return idsAsVector(tokenIds);
                }

                @Override
                public void close() throws OrtException {
                    throw new OrtException("scripted release failure");
                }
            };
        });
        var request = new FutureTask<Void>(() -> {
            model.awaitLoaded();
            return null;
        });
        Thread.ofVirtual().start(request);
        loadStarted.await();

        model.close();
        loadReleased.countDown();

        assertThatThrownBy(() -> request.get(10, SECONDS)).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(CancellationException.class)
                .satisfies(cancellation -> assertThat(cancellation.getSuppressed()).singleElement().isInstanceOf(OrtException.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void close_shouldReleaseTheModelOnlyAfterTheRunningEncodeEnds_loggingAFailedRelease(boolean failsToRelease) throws Exception {
        var encoding = new CountDownLatch(1);
        var encodeReleased = new CountDownLatch(1);
        var released = new AtomicBoolean();
        model = withEncoderLoader(MODEL_FILES, _ -> new HeldEncoder(encoding, encodeReleased, released, failsToRelease));
        var request = new FutureTask<>(() -> model.embedDocuments(List.of("a")));
        Thread.ofVirtual().start(request);
        encoding.await();

        model.close();
        var releasedDuringTheEncode = released.get();
        encodeReleased.countDown();

        assertThat(request.get(10, SECONDS).embeddings()).hasSize(1);
        assertThat(releasedDuringTheEncode).isFalse();
        assertThat(released).isTrue();
        var expectedWarnings = failsToRelease ? List.of("Could not release the closed text embedding model.") : List.<String>of();
        assertThat(logged.list).filteredOn(event -> event.getLevel() == Level.WARN)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactlyElementsOf(expectedWarnings);
    }

    @Test
    void close_shouldReleaseTheLoadedModel_andCancelEveryLaterRequest() throws Exception {
        var released = new AtomicBoolean();
        model = withEncoderLoader(MODEL_FILES, _ -> new ClosableEncoder(released));
        model.awaitLoaded();

        model.close();

        assertThat(released).isTrue();
        assertThatThrownBy(() -> model.embedQueries(List.of("a"))).isInstanceOf(CancellationException.class);
    }

    @Test
    void awaitLoaded_shouldThrowACancellation_andKeepTheInterrupt_whenItsWaitIsInterrupted() throws Exception {
        model = withEncoderLoader(MODEL_FILES, blockingLoad(loadStarted, loadReleased, loads));
        model.startWarmUp();
        loadStarted.await();
        var stillInterrupted = new AtomicBoolean();
        var request = new FutureTask<Void>(() -> {
            try {
                model.awaitLoaded();
            } finally {
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            }
            return null;
        });
        var thread = Thread.ofVirtual().start(request);
        awaitParked(thread);

        thread.interrupt();

        assertThatThrownBy(() -> request.get(10, SECONDS)).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(CancellationException.class).hasCauseInstanceOf(InterruptedException.class);
        assertThat(stillInterrupted).isTrue();
        loadReleased.countDown();
    }

    private RunnerOpener<Encoder> countingLoads(Encoder encoder) {
        return _ -> {
            loads.incrementAndGet();
            return encoder;
        };
    }

    private FutureTask<Void> waitingForTheModel() {
        var request = new FutureTask<Void>(() -> {
            model.awaitLoaded();
            return null;
        });
        awaitParked(Thread.ofVirtual().start(request));
        return request;
    }

    private static void copyEchoModelFiles(Path modelDirectory) throws IOException {
        copyTokenizerFile(modelDirectory);
        Files.createDirectory(modelDirectory.resolve("onnx"));
        // A graph with the export's five inputs whose sentence_embedding is the token ids times the attention mask.
        try (var encoder = TextEmbeddingModelTest.class.getResourceAsStream("echo_text_encoder.onnx")) {
            Files.copy(Objects.requireNonNull(encoder), modelDirectory.resolve("onnx/model.onnx"));
        }
    }

    private static String loadFailureOf(Path modelDirectory) {
        return "%s%s".formatted(LOAD_FAILURE, modelDirectory.toAbsolutePath());
    }

    private static void awaitParked(Thread thread) {
        var deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.WAITING);
    }

    private static boolean awaitQuietly(CountDownLatch latch) {
        try {
            return latch.await(10, SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Waits like a native call that ignores interrupts, and tells whether the wait was left without an interrupt. */
    private static boolean awaitUninterruptibly(CountDownLatch latch) {
        var interrupted = false;
        while (true) {
            try {
                latch.await();
                return !interrupted;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
    }

    private record HeldEncoder(CountDownLatch encoding, CountDownLatch encodeReleased, AtomicBoolean released, boolean failsToRelease)
            implements Encoder {

        @Override
        public float[] encode(long[] tokenIds) {
            encoding.countDown();
            awaitUninterruptibly(encodeReleased);
            return idsAsVector(tokenIds);
        }

        @Override
        public void close() throws OrtException {
            released.set(true);
            if (failsToRelease) {
                throw new OrtException("scripted release failure");
            }
        }
    }

    private record ClosableEncoder(AtomicBoolean released) implements Encoder {

        @Override
        public float[] encode(long[] tokenIds) {
            return idsAsVector(tokenIds);
        }

        @Override
        public void close() {
            released.set(true);
        }
    }
}
