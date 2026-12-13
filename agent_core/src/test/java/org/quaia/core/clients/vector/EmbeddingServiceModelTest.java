// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.EmbeddingServiceSettings;
import org.quaia.core.clients.HttpCalls.HttpCallException;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.badRequest;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serviceUnavailable;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class EmbeddingServiceModelTest {
    private static final String DOCUMENTS = "/embed-document-text";
    private static final String QUERIES = "/embed-query-text";
    private static final String FLAKY = "flaky";

    private WireMockServer service;
    private AgentConfig config;
    private final EmbeddingServiceSettings embeddingServiceSettings = mock(EmbeddingServiceSettings.class);

    @BeforeEach
    void setUp() {
        service = new WireMockServer(wireMockConfig().dynamicPort().extensions(new IndexEmbeddings()));
        service.start();
        config = mock(AgentConfig.class);
        lenient().when(config.embeddingService()).thenReturn(embeddingServiceSettings);
        when(embeddingServiceSettings.url()).thenReturn(Optional.of(service.baseUrl()));
        when(config.getInternalServiceApiKey()).thenReturn(Optional.of("internal-key"));
        when(embeddingServiceSettings.timeout()).thenReturn(Duration.ofSeconds(5));
        when(embeddingServiceSettings.maxRetries()).thenReturn(3);
        when(embeddingServiceSettings.retryBackoffCap()).thenReturn(Duration.ofMillis(5));
        when(embeddingServiceSettings.maxBatchSize()).thenReturn(32);
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    @Test
    void embedDocuments_shouldPostTheTextsWithTheApiKey_andReturnTheDenseVectorsAndTheModel() {
        service.stubFor(post(DOCUMENTS).willReturn(okJson("""
                {"model": "embeddinggemma", "embeddings": [{"dense": [0.1, 0.2, 0.3]}, {"dense": [0.4, 0.5, 0.6]}]}""")));

        var result = new EmbeddingServiceModel(config).embedDocuments(List.of("one", "two"));

        assertThat(result.model()).isEqualTo("embeddinggemma");
        assertThat(result.embeddings()).extracting(embedding -> embedding.vector()[2]).containsExactly(0.3f, 0.6f);
        service.verify(postRequestedFor(urlEqualTo(DOCUMENTS))
                .withHeader("X-API-Key", equalTo("internal-key"))
                .withRequestBody(equalToJson("{\"texts\": [\"one\", \"two\"]}")));
    }

    @Test
    void embedQueries_shouldUseTheQueryEndpoint_andSendNoApiKey_whenNoneIsConfigured() {
        when(config.getInternalServiceApiKey()).thenReturn(Optional.empty());
        service.stubFor(post(QUERIES).willReturn(okJson("{\"model\": \"m\", \"embeddings\": [{\"dense\": [1.0]}]}")));

        new EmbeddingServiceModel(config).embedQueries(List.of("query"));

        service.verify(postRequestedFor(urlEqualTo(QUERIES)).withHeader("X-API-Key", absent()));
    }

    @Test
    void embedDocuments_shouldSliceTheTextsToTheBatchLimit_andKeepTheirOrder() {
        service.stubFor(post(DOCUMENTS).willReturn(aResponse().withTransformers(IndexEmbeddings.NAME)));
        var texts = IntStream.range(0, 70).mapToObj("text-%d"::formatted).toList();

        var result = new EmbeddingServiceModel(config).embedDocuments(texts);

        var sliceSizes = service.getAllServeEvents().stream()
                .map(event -> event.getRequest().getBodyAsString().split("text-").length - 1)
                .sorted()
                .toList();
        assertThat(sliceSizes).containsExactly(6, 32, 32);
        assertThat(result.embeddings()).extracting(embedding -> (int) embedding.vector()[0])
                .containsExactlyElementsOf(IntStream.range(0, 70).boxed().toList());
    }

    @Test
    void embedDocuments_shouldFail_whenTwoSlicesReportDifferentModels() {
        when(embeddingServiceSettings.maxBatchSize()).thenReturn(1);
        service.stubFor(post(DOCUMENTS).inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(okJson("{\"model\": \"model-a\", \"embeddings\": [{\"dense\": [0.1]}]}")).willSetStateTo("second"));
        service.stubFor(post(DOCUMENTS).inScenario(FLAKY).whenScenarioStateIs("second")
                .willReturn(okJson("{\"model\": \"model-b\", \"embeddings\": [{\"dense\": [0.1]}]}")));

        assertThatThrownBy(() -> new EmbeddingServiceModel(config).embedDocuments(List.of("one", "two")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The embedding service switched models within one request: 'model-a', then 'model-b'.");
    }

    @Test
    @Timeout(10)
    void embedDocuments_shouldRetryARetryableStatus_waitingNoLongerThanTheCap_evenWhenTheServiceAsksForMore() {
        service.stubFor(post(DOCUMENTS).inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(serviceUnavailable().withHeader("Retry-After", "120")).willSetStateTo("recovered"));
        service.stubFor(post(DOCUMENTS).inScenario(FLAKY).whenScenarioStateIs("recovered")
                .willReturn(okJson("{\"model\": \"m\", \"embeddings\": [{\"dense\": [0.1]}]}")));

        assertThat(new EmbeddingServiceModel(config).embedDocuments(List.of("text")).model()).isEqualTo("m");
        service.verify(2, postRequestedFor(urlEqualTo(DOCUMENTS)));
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 502, 503, 504})
    void embedDocuments_shouldMakeEveryConfiguredAttempt_whenTheServiceKeepsAnsweringWithARetryableStatus(int status) {
        service.stubFor(post(DOCUMENTS).willReturn(aResponse().withStatus(status)));

        assertThatThrownBy(() -> new EmbeddingServiceModel(config).embedDocuments(List.of("text")))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(status));
        service.verify(3, postRequestedFor(urlEqualTo(DOCUMENTS)));
    }

    @Test
    void embedDocuments_shouldFailAtOnce_whenTheStatusIsNotRetryable() {
        service.stubFor(post(DOCUMENTS).willReturn(badRequest()));

        assertThatThrownBy(() -> new EmbeddingServiceModel(config).embedDocuments(List.of("text")))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
        service.verify(1, postRequestedFor(urlEqualTo(DOCUMENTS)));
    }

    @Test
    void embedDocuments_shouldRetry_whenTheServiceDoesNotAnswerInTime() {
        when(embeddingServiceSettings.timeout()).thenReturn(Duration.ofMillis(300));
        service.stubFor(post(DOCUMENTS).inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(okJson("{}").withFixedDelay(2_000)).willSetStateTo("answered"));
        service.stubFor(post(DOCUMENTS).inScenario(FLAKY).whenScenarioStateIs("answered")
                .willReturn(okJson("{\"model\": \"m\", \"embeddings\": [{\"dense\": [0.1]}]}")));

        assertThat(new EmbeddingServiceModel(config).embedDocuments(List.of("text")).embeddings()).hasSize(1);
        service.verify(2, postRequestedFor(urlEqualTo(DOCUMENTS)));
    }

    @Test
    void embedDocuments_shouldFail_whenTheServiceUrlIsNotConfigured() {
        when(embeddingServiceSettings.url()).thenReturn(Optional.empty());

        assertThatThrownBy(() -> new EmbeddingServiceModel(config).embedDocuments(List.of("text")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("EMBEDDING_SERVICE_URL is not configured.");
    }

    @Test
    void embedDocuments_shouldFailWithoutCallingTheService_whenNoAttemptIsConfigured() {
        when(embeddingServiceSettings.maxRetries()).thenReturn(0);

        assertThatThrownBy(() -> new EmbeddingServiceModel(config).embedDocuments(List.of("text")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The embedding service was not called: 0 retries are configured.");
        service.verify(0, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"embeddings\": [{\"dense\": [0.1]}]}", "{\"model\": \"m\", \"embeddings\": []}",
            "{\"model\": \"m\", \"embeddings\": [{\"sparse\": {}}]}"})
    void embedDocuments_shouldFail_whenTheAnswerLacksTheModelOrADenseVectorPerText(String answer) {
        service.stubFor(post(DOCUMENTS).willReturn(okJson(answer)));

        assertThatThrownBy(() -> new EmbeddingServiceModel(config).embedDocuments(List.of("text")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void embedDocuments_shouldRefuseAnEmptyBatch() {
        assertThatThrownBy(() -> new EmbeddingServiceModel(config).embedDocuments(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void constructor_shouldReject_whenTheBatchLimitIsBelowOne() {
        when(embeddingServiceSettings.maxBatchSize()).thenReturn(0);

        assertThatThrownBy(() -> new EmbeddingServiceModel(config)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void embedDocuments_shouldLogTheCallWithItsTextCount_andItsDuration() {
        service.stubFor(post(DOCUMENTS).willReturn(okJson("{\"model\": \"m\", \"embeddings\": [{\"dense\": [0.1]}, {\"dense\": [0.2]}]}")));

        var messages = loggedMessagesOf(EmbeddingServiceModel.class,
                () -> new EmbeddingServiceModel(config).embedDocuments(List.of("one", "two")));

        assertThat(messages).hasSize(2);
        assertThat(messages.getFirst()).isEqualTo("Calling the embedding service /embed-document-text (2 text(s))...");
        assertThat(messages.getLast()).matches("Embedding service call completed in \\d+ ms");
    }

    /** Answers with one dense vector per text, whose only value is the number in the text, so that the order can be checked. */
    private static final class IndexEmbeddings implements ResponseTransformerV2 {
        static final String NAME = "index-embeddings";
        private static final Pattern TEXT_NUMBER = Pattern.compile("text-(\\d+)");

        @Override
        public Response transform(Response response, ServeEvent serveEvent) {
            var body = serveEvent.getRequest().getBodyAsString();
            var embeddings = TEXT_NUMBER.matcher(body).results()
                    .map(match -> "{\"dense\": [%s]}".formatted(match.group(1)))
                    .toList();
            var answer = "{\"model\": \"m\", \"embeddings\": [%s]}".formatted(String.join(", ", embeddings));
            return Response.Builder.like(response).but().status(200).body(answer).build();
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public String getName() {
            return NAME;
        }
    }
}
