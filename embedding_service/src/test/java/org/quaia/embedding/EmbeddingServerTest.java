// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.read.ListAppender;
import dev.langchain4j.data.embedding.Embedding;
import io.avaje.inject.BeanScope;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.EmbeddingServiceCall;
import org.quaia.core.clients.TextEmbedder.TextEmbeddings;
import org.quaia.embedding.TextEmbeddingModel.TextTooLongException;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.embedding.EmbeddingServer.DOCUMENT_PATH;
import static org.quaia.embedding.EmbeddingServer.QUERY_PATH;
import static org.quaia.embedding.TestTextEmbeddingModels.MODEL_FILES;
import static org.quaia.embedding.TestTextEmbeddingModels.blockingLoad;
import static org.quaia.embedding.TestTextEmbeddingModels.echoedVectorOf;
import static org.quaia.embedding.TestTextEmbeddingModels.withEncoderLoader;

class EmbeddingServerTest {
    private static final String KEY = "internal-key";
    private static final String HELLO = "{\"texts\": [\"hello\"]}";
    private static final String UNAUTHORIZED = "{\"detail\":\"Unauthorized\"}";
    private static final String INTERNAL_ERROR = "{\"detail\":\"Internal Server Error\"}";
    private static final String NOT_READY = "{\"detail\":\"Model not ready\"}";
    private static final int TEXT_LIMIT_BYTES = 10_000_000;
    private static final String LOAD_FAILURE = "Could not load the text embedding model from ";

    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger serverLogger = (Logger) LoggerFactory.getLogger(EmbeddingServer.class);
    private final TextEmbeddingModel model = mock(TextEmbeddingModel.class);
    private BeanScope scope;
    private @Nullable TextEmbeddingModel fixtureModel;
    private EmbeddingServer server;
    private int port;

    @BeforeEach
    void captureLogs() {
        logged.start();
        serverLogger.addAppender(logged);
    }

    @AfterEach
    void stop() throws Exception {
        serverLogger.detachAppender(logged);
        if (scope != null) {
            scope.close();
        }
        if (fixtureModel != null) {
            fixtureModel.close();
        }
    }

    @Test
    void start_shouldServeOnTheConfiguredPort_andLogItsStart() throws Exception {
        startWithTheRealModel(Map.of());

        assertThat(get("/health").statusCode()).isEqualTo(200);
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getFormattedMessage()).isEqualTo("Embedding service started on 0.0.0.0:%d".formatted(port));
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = KEY)
    void health_shouldAnswerOkWithoutAKeyAndWithoutTouchingTheModel(@Nullable String configuredKey) throws Exception {
        start(keyed(configuredKey));

        var response = get("/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"ok\"}");
        verifyOnlyWarmedUp();
    }

    @Test
    void ready_shouldAnswer503AndLogTheLoadFailure_whileTheTextModelIsNotLoaded() throws Exception {
        startWithTheRealModel(Map.of("INTERNAL_SERVICE_API_KEY", KEY));

        var response = get("/ready");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo(NOT_READY);
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo("The text embedding model failed to load.");
            assertThat(event.getThrowableProxy().getMessage()).startsWith(LOAD_FAILURE);
        });
    }

    @Test
    void ready_shouldAnswerReady_onceTheTextModelIsLoaded() throws Exception {
        start(Map.of("INTERNAL_SERVICE_API_KEY", KEY));

        var response = get("/ready");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"ready\"}");
        verify(model).awaitLoaded();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NONE", textBlock = """
            /embed-document-text | NONE
            /embed-document-text | wrong-key
            /embed-document-text | internal-key-suffix
            /embed-query-text    | INTERNAL-KEY
            /embed-query-text    | ''
            /embed-query-text    | internal-kéy
            """)
    void embed_shouldRefuseWith401BeforeReadingTheBody_whenTheKeyIsMissingOrWrong(String path, @Nullable String sentKey)
            throws Exception {
        start(keyed(KEY));

        var response = post(path, "{not json", sentKey);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).isEqualTo(UNAUTHORIZED);
        verifyOnlyWarmedUp();
    }

    @Test
    void embed_shouldLetARequestWithoutAKeyThrough_whenNoKeyIsConfigured() throws Exception {
        start(Map.of());
        givenDocumentEmbeddings(List.of(new float[]{0.1f}));

        assertThat(post(DOCUMENT_PATH, HELLO, null).statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void embed_shouldLetARequestWithoutAKeyThrough_whenTheConfiguredKeyIsBlank(String blankKey) throws Exception {
        port = freePort();
        var portText = String.valueOf(port);
        var config = new EmbeddingConfig(environment(Map.of("PORT", portText))) {
            @Override
            protected Optional<String> getProperty(String key, String envVar, boolean isSecret) {
                return "INTERNAL_SERVICE_API_KEY".equals(envVar) ? Optional.of(blankKey) : super.getProperty(key, envVar, isSecret);
            }
        };
        start(config, model);
        givenDocumentEmbeddings(List.of(new float[]{0.1f}));

        var response = post(DOCUMENT_PATH, HELLO, null);

        assertThat(config.getInternalServiceApiKey()).isEmpty();
        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void embedDocumentText_shouldAnswerOneDenseVectorPerText_withTheModelsName() throws Exception {
        start(keyed(KEY));
        givenDocumentEmbeddings(List.of(new float[]{0.1f, 0.2f}, new float[]{0.3f, 0.4f}));

        var response = post(DOCUMENT_PATH, "{\"texts\": [\"a\", \"b\"]}", KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"embeddings\":[{\"dense\":[0.1,0.2]},{\"dense\":[0.3,0.4]}],\"model\":\"test-model\"}");
        verify(model).embedDocuments(List.of("a", "b"));
        verify(model, never()).embedQueries(anyList());
    }

    @Test
    void embedQueryText_shouldEmbedTheTextsAsQueries() throws Exception {
        start(keyed(KEY));
        when(model.embedQueries(List.of("hello"))).thenReturn(embeddings(List.of(new float[]{0.3f, 0.4f})));

        var response = post(QUERY_PATH, HELLO, KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"embeddings\":[{\"dense\":[0.3,0.4]}],\"model\":\"test-model\"}");
        verify(model, never()).embedDocuments(anyList());
    }

    @Test
    void embed_shouldIgnoreUnknownFields_andAcceptAnEmptyText() throws Exception {
        start(keyed(KEY));
        when(model.embedDocuments(List.of(""))).thenReturn(embeddings(List.of(new float[]{0.5f})));

        var response = post(DOCUMENT_PATH, "{\"texts\": [\"\"], \"model\": \"other\"}", KEY);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {}                          | texts is required
            {"texts": null}             | texts is required
            {"texts": []}               | texts must hold at least one text
            {"texts": ["a", null]}      | texts must not hold a null
            """)
    void embed_shouldAnswer422WithTheReason_whenTheTextsAreMissingOrEmpty(String body, String reason) throws Exception {
        start(keyed(KEY));

        var response = post(DOCUMENT_PATH, body, KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"%s\"}".formatted(reason));
        verifyOnlyWarmedUp();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{not json", "[]", "null", "{\"texts\": [1]}", "{\"texts\": [true]}", "{\"texts\": [{\"a\": 1}]}",
            "{\"texts\": \"hello\"}"})
    void embed_shouldAnswer422_whenTheBodyIsMalformedOrATextIsNoText(String body) throws Exception {
        start(keyed(KEY));

        var response = post(QUERY_PATH, body, KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).startsWith("{\"detail\":\"");
        verifyOnlyWarmedUp();
    }

    @Test
    void embed_shouldAnswer422_whenTheBatchExceedsTheLimit_beforeCheckingTheLengths() throws Exception {
        start(Map.of("EMBEDDING_MAX_BATCH_SIZE", "2", "EMBEDDING_MAX_TEXT_LENGTH", "1"));

        var response = post(DOCUMENT_PATH, "{\"texts\": [\"long\", \"b\", \"c\"]}", null);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Batch of 3 exceeds the limit of 2 texts.\"}");
        verifyOnlyWarmedUp();
    }

    @Test
    void embed_shouldAcceptABatchOfExactlyTheLimit() throws Exception {
        start(Map.of("EMBEDDING_MAX_BATCH_SIZE", "2"));
        givenDocumentEmbeddings(List.of(new float[]{0.1f}, new float[]{0.2f}));

        assertThat(post(DOCUMENT_PATH, "{\"texts\": [\"a\", \"b\"]}", null).statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            '["abcd"]'               | Text at index 0 is 4 characters long, exceeding the limit of 3.
            '["ok", "a\\ud83d\\ude00bc"]' | Text at index 1 is 4 characters long, exceeding the limit of 3.
            """)
    void embed_shouldAnswer422_whenATextExceedsTheLengthLimitInCodePoints(String texts, String reason) throws Exception {
        start(Map.of("EMBEDDING_MAX_TEXT_LENGTH", "3"));

        var response = post(DOCUMENT_PATH, "{\"texts\": %s}".formatted(texts), null);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"%s\"}".formatted(reason));
        verifyOnlyWarmedUp();
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "a\\ud83d\\ude00b"})
    void embed_shouldAcceptATextOfExactlyTheLengthLimit_countingASupplementaryCharacterOnce(String text) throws Exception {
        start(Map.of("EMBEDDING_MAX_TEXT_LENGTH", "3"));
        when(model.embedDocuments(anyList())).thenReturn(embeddings(List.of(new float[]{0.1f})));

        var response = post(DOCUMENT_PATH, "{\"texts\": [\"%s\"]}".formatted(text), null);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {DOCUMENT_PATH, QUERY_PATH})
    void embed_shouldLogTheFailureAndAnswer500_whenTheModelCannotEmbed(String path) throws Exception {
        startWithTheRealModel(Map.of("INTERNAL_SERVICE_API_KEY", KEY));

        var response = post(path, HELLO, KEY);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo(INTERNAL_ERROR);
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo("Embedding the texts failed");
            assertThat(event.getThrowableProxy().getMessage()).startsWith(LOAD_FAILURE);
        });
    }

    @Test
    void embed_shouldLogAnErrorOfTheModel_andLetItPropagate() throws Exception {
        start(keyed(KEY));
        doThrow(new LinkageError("scripted error")).when(model).embedDocuments(anyList());

        var response = post(DOCUMENT_PATH, HELLO, KEY);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo(INTERNAL_ERROR);
        assertThat(logged.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo("Embedding the texts failed");
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(LinkageError.class.getName());
        });
    }

    @Test
    void embed_shouldReadABodyOfUpToTenMegabytes_andRefuseALargerOneWith413() throws Exception {
        start(keyed(KEY));
        var bodyAtTheLimit = bodyOfLength(TEXT_LIMIT_BYTES);

        var read = post(DOCUMENT_PATH, bodyAtTheLimit, KEY);
        var refused = post(DOCUMENT_PATH, "%s ".formatted(bodyAtTheLimit), KEY);

        assertThat(read.statusCode()).isEqualTo(422);
        assertThat(read.body()).contains("exceeding the limit of 50000");
        assertThat(refused.statusCode()).isEqualTo(413);
        assertThat(refused.body()).isEqualTo("Content Too Large");
        verifyOnlyWarmedUp();
    }

    @Test
    void close_shouldStopServing() throws Exception {
        start(Map.of());

        server.close();

        assertThatThrownBy(() -> get("/health")).isInstanceOf(ConnectException.class);
    }

    @Test
    void logging_shouldNameTheServiceInItsLogFile() {
        var root = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME);

        var appender = root.getAppender("FILE");

        assertThat(appender).isInstanceOf(FileAppender.class);
        assertThat(Path.of(((FileAppender<?>) appender).getFile()).getFileName()).hasToString("embedding_service.log");
    }

    @Test
    void beanScope_shouldBuild_fromTheModulesConfigurationAlone() {
        try (var defaultScope = BeanScope.builder().build()) {
            assertThat(defaultScope.get(EmbeddingConfig.class).getAgentVersion()).isEqualTo("1.0.0");
            assertThat(defaultScope.get(AgentConfig.class)).isSameAs(defaultScope.get(EmbeddingConfig.class));
            assertThat(defaultScope.get(EmbeddingServer.class)).isSameAs(defaultScope.get(EmbeddingServer.class));
            assertThat(defaultScope.get(TextEmbeddingModel.class)).isSameAs(defaultScope.get(TextEmbeddingModel.class));
        }
    }

    @Test
    void start_shouldServeAtOnce_andLoadTheModelInTheBackground() throws Exception {
        var release = new CountDownLatch(1);
        var loadStarted = new CountDownLatch(1);
        start(Map.of(), withEncoderLoader(MODEL_FILES, blockingLoad(loadStarted, release, new AtomicInteger())));
        loadStarted.await();

        var health = get("/health");
        release.countDown();

        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage).contains("Starting warm-up of the text embedding model.");
    }

    @Test
    void ready_shouldWaitForTheRunningLoad_andAnswerReady_onceItSucceeded() throws Exception {
        var release = new CountDownLatch(1);
        var loadStarted = new CountDownLatch(1);
        var loads = new AtomicInteger();
        start(Map.of(), withEncoderLoader(MODEL_FILES, blockingLoad(loadStarted, release, loads)));
        loadStarted.await();

        var ready = sendAsync(HttpRequest.newBuilder(uri("/ready")).GET().build());
        awaitARequestWaitingForTheModel();
        release.countDown();

        assertThat(ready.get(10, SECONDS).statusCode()).isEqualTo(200);
        assertThat(ready.get().body()).isEqualTo("{\"status\":\"ready\"}");
        assertThat(loads).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /embed-document-text | 'title: none | text: '
            /embed-query-text    | 'task: search result | query: '
            """)
    void embed_shouldEncodeEachTextAfterThePromptOfItsRoute_inTheOrderOfTheTexts(String path, String prompt) throws Exception {
        start(Map.of(), TestTextEmbeddingModels.echoingTokenIds());

        var response = post(path, "{\"texts\": [\"first\", \"second\"]}", null);

        assertThat(response.statusCode()).isEqualTo(200);
        var answer = fromJson(response.body(), EmbeddingServiceCall.Response.class);
        assertThat(answer.model()).isEqualTo(TestTextEmbeddingModels.MODEL_NAME);
        assertThat(answer.embeddings()).extracting(EmbeddingServiceCall.Embedding::dense)
                .containsExactly(echoedVectorOf(prompt.concat("first")), echoedVectorOf(prompt.concat("second")));
    }

    @Test
    void embed_shouldAnswer422WithTheReason_withoutAnErrorLine_whenATextExceedsTheTokenBudget() throws Exception {
        start(keyed(KEY));
        var reason = "Text at index 0 is 9 tokens long, exceeding the limit of 8 tokens.";
        when(model.embedDocuments(anyList())).thenThrow(new TextTooLongException(reason));

        var response = post(DOCUMENT_PATH, HELLO, KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"%s\"}".formatted(reason));
        assertThat(logged.list).noneMatch(event -> event.getLevel() == Level.ERROR);
    }

    @Test
    void embed_shouldAnswer500WithoutAnErrorLine_whenTheModelIsClosedWhileTheRequestWaits() throws Exception {
        start(keyed(KEY));
        when(model.embedDocuments(anyList())).thenThrow(new CancellationException("The text embedding model is closed."));

        var response = post(DOCUMENT_PATH, HELLO, KEY);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo(INTERNAL_ERROR);
        assertThat(logged.list).noneMatch(event -> event.getLevel() == Level.ERROR);
    }

    /** Returns once a request thread is parked in {@link TextEmbeddingModel#awaitLoaded}, which the warm-up thread never calls. */
    private static void awaitARequestWaitingForTheModel() {
        var deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var threads = Thread.getAllStackTraces().entrySet();
            if (threads.stream().anyMatch(thread -> isWaitingForTheModel(thread.getKey(), thread.getValue()))) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("No request waited for the model.");
    }

    private static boolean isWaitingForTheModel(Thread thread, StackTraceElement[] frames) {
        return thread.getState() == Thread.State.WAITING && Arrays.stream(frames).anyMatch(frame ->
                frame.getClassName().equals(TextEmbeddingModel.class.getName()) && frame.getMethodName().equals("awaitLoaded"));
    }

    private void verifyOnlyWarmedUp() {
        verify(model).startWarmUp();
        verifyNoMoreInteractions(model);
    }

    private static Map<String, String> keyed(@Nullable String key) {
        return key == null ? Map.of() : Map.of("INTERNAL_SERVICE_API_KEY", key);
    }

    private void givenDocumentEmbeddings(List<float[]> vectors) {
        when(model.embedDocuments(anyList())).thenReturn(embeddings(vectors));
    }

    private static TextEmbeddings embeddings(List<float[]> vectors) {
        return new TextEmbeddings(vectors.stream().map(Embedding::from).toList(), "test-model");
    }

    private void start(Map<String, String> environment) {
        start(environment, model);
    }

    private void startWithTheRealModel(Map<String, String> environment) {
        start(environment, null);
    }

    private void start(Map<String, String> environment, @Nullable TextEmbeddingModel embeddingModel) {
        if (embeddingModel != model) {
            fixtureModel = embeddingModel;
        }
        port = freePort();
        var withPort = new HashMap<>(environment);
        withPort.put("PORT", String.valueOf(port));
        start(new EmbeddingConfig(environment(withPort)), embeddingModel);
    }

    private void start(EmbeddingConfig config, @Nullable TextEmbeddingModel embeddingModel) {
        var builder = BeanScope.builder().bean(EmbeddingConfig.class, config).bean(AgentConfig.class, config);
        if (embeddingModel != null) {
            builder.bean(TextEmbeddingModel.class, embeddingModel);
        }
        scope = builder.build();
        server = scope.get(EmbeddingServer.class);
        server.start();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).GET().build());
    }

    private HttpResponse<String> post(String path, String body, @Nullable String key) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
        if (key != null) {
            request.header("X-API-Key", key);
        }
        return send(request.build());
    }

    private static String bodyOfLength(int length) {
        var template = "{\"texts\": [\"%s\"]}";
        return template.formatted("a".repeat(length - template.formatted("").length()));
    }

    private URI uri(String path) {
        return URI.create("http://localhost:%d%s".formatted(port, path));
    }

    private static CompletableFuture<HttpResponse<String>> sendAsync(HttpRequest request) {
        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        return client.sendAsync(request, BodyHandlers.ofString()).whenComplete((_, _) -> client.close());
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request, BodyHandlers.ofString());
        }
    }
}
