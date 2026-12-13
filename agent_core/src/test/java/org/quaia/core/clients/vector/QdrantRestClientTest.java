// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.vector.QdrantRestClient.DenseSearch;
import org.quaia.core.clients.vector.QdrantRestClient.PayloadSelection;
import org.quaia.core.clients.vector.QdrantRestClient.VectorParams;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchAny;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.badRequest;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.clients.vector.QdrantRestClient.PayloadSelection.WHOLE_PAYLOAD;

class QdrantRestClientTest {
    private static final RetryPolicy QUICK_RETRIES = new RetryPolicy(2, 1, 0, 2, 30_000, 0);
    private static final String COLLECTION = "/collections/jira_issues";
    private static final String QUERY_BATCH = COLLECTION + "/points/query/batch";
    private static final String FLAKY = "flaky";
    private static final String EMPTY_BATCH = "{\"result\": [{\"points\": []}], \"status\": \"ok\", \"time\": 0.001}";
    private static final DenseSearch SINGLE_SEARCH = new DenseSearch(new float[]{1f}, "dense", null, 5, null, WHOLE_PAYLOAD);

    private WireMockServer qdrant;
    private AgentConfig config;
    private final QdrantSettings qdrantSettings = mock(QdrantSettings.class);

    @BeforeEach
    void setUp() {
        qdrant = new WireMockServer(wireMockConfig().dynamicPort());
        qdrant.start();
        config = mock(AgentConfig.class);
        lenient().when(config.qdrant()).thenReturn(qdrantSettings);
        when(qdrantSettings.url()).thenReturn(qdrant.baseUrl());
        when(qdrantSettings.apiKey()).thenReturn(Optional.of("qdrant-key"));
        when(qdrantSettings.timeout()).thenReturn(Duration.ofSeconds(5));
    }

    @AfterEach
    void stopQdrant() {
        qdrant.stop();
    }

    @Test
    void collectionVectors_shouldReadTheNamedVectorsAndTheSparseOnes_withTheApiKey() {
        qdrant.stubFor(get(COLLECTION).willReturn(okJson("""
                {"result": {"status": "green", "config": {"params": {
                  "vectors": {"dense": {"size": 768, "distance": "Cosine"}},
                  "sparse_vectors": {"bm25": {}, "splade": {}}}}}, "status": "ok"}""")));

        var vectors = client().collectionVectors("jira_issues");

        assertThat(vectors.dense()).containsExactly(Map.entry("dense", new VectorParams(768, "Cosine")));
        assertThat(vectors.sparse()).containsExactlyInAnyOrder("bm25", "splade");
        qdrant.verify(getRequestedFor(urlEqualTo(COLLECTION)).withHeader("api-key", equalTo("qdrant-key")));
    }

    @Test
    void collectionVectors_shouldFindNoNamedVector_whenTheCollectionHasASingleUnnamedOne_andSendNoApiKeyWhenNoneIsSet() {
        when(qdrantSettings.apiKey()).thenReturn(Optional.empty());
        qdrant.stubFor(get(COLLECTION).willReturn(okJson("""
                {"result": {"config": {"params": {"vectors": {"size": 3, "distance": "Cosine"}}}}}""")));

        var vectors = client().collectionVectors("jira_issues");

        assertThat(vectors.dense()).isEmpty();
        assertThat(vectors.sparse()).isEmpty();
        qdrant.verify(getRequestedFor(urlEqualTo(COLLECTION)).withHeader("api-key", absent()));
    }

    @Test
    void queryBatch_shouldSendEverySearchWithItsFilterLimitAndThreshold_andReturnTheHitsPerSearch() {
        qdrant.stubFor(post(QUERY_BATCH).willReturn(okJson("""
                {"result": [
                  {"points": [{"id": 10001, "version": 3, "score": 0.91, "payload": {"key": "KAN-1"}}]},
                  {"points": [{"id": "2f1c7e0e-0000-4000-8000-000000000000", "version": 1, "score": 0.7}]}],
                 "status": "ok"}""")));
        var filter = new VectorFilter(List.of(new FieldCondition("issueType", new MatchValue("Bug"))),
                List.of(new FieldCondition("status", new MatchAny(List.of("Done", "Closed")))));
        var searches = List.of(new DenseSearch(new float[]{0.5f, 0.25f}, "dense", filter, 7, 0.5, WHOLE_PAYLOAD),
                new DenseSearch(new float[]{1f}, "dense", filter, 7, 0.5, WHOLE_PAYLOAD));

        var hits = client().queryBatch("jira_issues", searches);

        assertThat(hits).hasSize(2);
        assertThat(hits.getFirst()).singleElement().satisfies(hit -> {
            assertThat(hit.id()).isEqualTo("10001");
            assertThat(hit.score()).isEqualTo(0.91);
            assertThat(hit.payload().path("key").asText()).isEqualTo("KAN-1");
        });
        assertThat(hits.getLast().getFirst().payload().isEmpty()).isTrue();
        qdrant.verify(postRequestedFor(urlEqualTo(QUERY_BATCH)).withRequestBody(equalToJson("""
                {"searches": [
                  {"query": [0.5, 0.25], "using": "dense", "limit": 7, "score_threshold": 0.5, "with_payload": true,
                   "filter": {"must": [{"key": "issueType", "match": {"value": "Bug"}}],
                              "must_not": [{"key": "status", "match": {"any": ["Done", "Closed"]}}]}},
                  {"query": [1.0], "using": "dense", "limit": 7, "score_threshold": 0.5, "with_payload": true,
                   "filter": {"must": [{"key": "issueType", "match": {"value": "Bug"}}],
                              "must_not": [{"key": "status", "match": {"any": ["Done", "Closed"]}}]}}]}""")));
    }

    @Test
    void queryBatch_shouldLeaveOutTheFilterAndTheThreshold_whenTheSearchHasNone_andAnEmptyMustNot() {
        qdrant.stubFor(post(QUERY_BATCH).willReturn(okJson(EMPTY_BATCH)));
        var filter = new VectorFilter(List.of(new FieldCondition("projectKey", new MatchValue("KAN"))), List.of());

        client().queryBatch("jira_issues", List.of(new DenseSearch(new float[]{1f}, "dense", null, 5, null, WHOLE_PAYLOAD),
                new DenseSearch(new float[]{1f}, "dense", filter, 5, null, WHOLE_PAYLOAD)));

        qdrant.verify(postRequestedFor(urlEqualTo(QUERY_BATCH)).withRequestBody(equalToJson("""
                {"searches": [{"query": [1.0], "using": "dense", "limit": 5, "with_payload": true},
                              {"query": [1.0], "using": "dense", "limit": 5, "with_payload": true,
                               "filter": {"must": [{"key": "projectKey", "match": {"value": "KAN"}}]}}]}""")));
    }

    @ParameterizedTest
    @ValueSource(ints = {502, 503, 504})
    void queryBatch_shouldRetryAGatewayFailure_andLogTheRetryWithTheOperation(int status) {
        qdrant.stubFor(post(QUERY_BATCH).inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(status)).willSetStateTo("recovered"));
        qdrant.stubFor(post(QUERY_BATCH).inScenario(FLAKY).whenScenarioStateIs("recovered").willReturn(okJson(EMPTY_BATCH)));

        var messages = loggedMessagesOf(HttpCalls.class,
                () -> client().queryBatch("jira_issues", List.of(SINGLE_SEARCH)));

        qdrant.verify(2, postRequestedFor(urlEqualTo(QUERY_BATCH)));
        assertThat(messages).containsExactly(
                "Qdrant (dense search in jira_issues) answered with HTTP %d (attempt 1/3), retrying in 1 ms".formatted(status));
    }

    @Test
    void queryBatch_shouldFailAfterThreeAttempts_whenTheGatewayKeepsFailing() {
        qdrant.stubFor(post(QUERY_BATCH).willReturn(aResponse().withStatus(503)));

        assertThatThrownBy(() -> client().queryBatch("jira_issues", List.of(SINGLE_SEARCH)))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(503));
        qdrant.verify(3, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void queryBatch_shouldNeverRetryAClientError() {
        qdrant.stubFor(post(QUERY_BATCH).willReturn(badRequest()));

        assertThatThrownBy(() -> client().queryBatch("jira_issues", List.of(SINGLE_SEARCH)))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
        qdrant.verify(1, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void queryBatch_shouldRetry_whenTheConnectionIsReset() {
        qdrant.stubFor(post(QUERY_BATCH).inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("recovered"));
        qdrant.stubFor(post(QUERY_BATCH).inScenario(FLAKY).whenScenarioStateIs("recovered").willReturn(okJson(EMPTY_BATCH)));

        client().queryBatch("jira_issues", List.of(SINGLE_SEARCH));

        qdrant.verify(2, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void queryBatch_shouldRetry_whenQdrantDoesNotAnswerInTime() {
        when(qdrantSettings.timeout()).thenReturn(Duration.ofMillis(300));
        qdrant.stubFor(post(QUERY_BATCH).inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(okJson(EMPTY_BATCH).withFixedDelay(2_000)).willSetStateTo("answered"));
        qdrant.stubFor(post(QUERY_BATCH).inScenario(FLAKY).whenScenarioStateIs("answered").willReturn(okJson(EMPTY_BATCH)));

        client().queryBatch("jira_issues", List.of(SINGLE_SEARCH));

        qdrant.verify(2, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void retrievePayload_shouldReturnThePayloadOfThePoint() {
        qdrant.stubFor(post("/collections/rag_metadata/points").willReturn(okJson("""
                {"result": [{"id": "29bb2c05-8f4a-5367-bf92-e1b37d7d37c9", "payload": {"model": "embeddinggemma"}}]}""")));

        var payload = client().retrievePayload("rag_metadata", "29bb2c05-8f4a-5367-bf92-e1b37d7d37c9");

        assertThat(payload).hasValueSatisfying(value -> assertThat(value.path("model").asText()).isEqualTo("embeddinggemma"));
        qdrant.verify(postRequestedFor(urlEqualTo("/collections/rag_metadata/points")).withRequestBody(equalToJson("""
                {"ids": ["29bb2c05-8f4a-5367-bf92-e1b37d7d37c9"], "with_payload": true}""")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"result\": []}", "{\"result\": [{\"id\": \"x\", \"payload\": {}}]}", "{\"result\": [{\"id\": \"x\"}]}"})
    void retrievePayload_shouldFindNothing_whenThePointOrItsPayloadIsMissing(String answer) {
        qdrant.stubFor(post("/collections/rag_metadata/points").willReturn(okJson(answer)));

        assertThat(client().retrievePayload("rag_metadata", "x")).isEmpty();
    }

    @Test
    void queryBatch_shouldAskForTheSelectedPayloadFieldsOnly_whenTheSearchNamesThem() {
        qdrant.stubFor(post(QUERY_BATCH).willReturn(okJson(EMPTY_BATCH)));

        client().queryBatch("jira_issues",
                List.of(new DenseSearch(new float[]{1f}, "dense", null, 5, null, new PayloadSelection(List.of("text", "pageNumber")))));

        qdrant.verify(postRequestedFor(urlEqualTo(QUERY_BATCH)).withRequestBody(equalToJson("""
                {"searches": [{"query": [1.0], "using": "dense", "limit": 5,
                               "with_payload": {"include": ["text", "pageNumber"]}}]}""")));
    }

    @Test
    void retrievePayloads_shouldReadEveryPointInOneCall_andReturnThePayloadsOfThePointsThatHaveOne() {
        qdrant.stubFor(post("/collections/confluence_documents/points").willReturn(okJson("""
                {"result": [{"id": "5d417914-f4cd-59ab-9252-13cc306b3751", "payload": {"image": "cG5n"}},
                            {"id": "4545293f-399f-5373-9a22-6d2d2ce2ee9e", "payload": {}},
                            {"id": 7}]}""")));

        var payloads = client().retrievePayloads("confluence_documents",
                List.of("5d417914-f4cd-59ab-9252-13cc306b3751", "4545293f-399f-5373-9a22-6d2d2ce2ee9e", "missing"));

        assertThat(payloads).containsOnlyKeys("5d417914-f4cd-59ab-9252-13cc306b3751");
        assertThat(payloads.get("5d417914-f4cd-59ab-9252-13cc306b3751").path("image").asText()).isEqualTo("cG5n");
        qdrant.verify(1, postRequestedFor(urlEqualTo("/collections/confluence_documents/points")).withRequestBody(equalToJson("""
                {"ids": ["5d417914-f4cd-59ab-9252-13cc306b3751", "4545293f-399f-5373-9a22-6d2d2ce2ee9e", "missing"],
                 "with_payload": true}""")));
    }

    @Test
    void scrollPayloads_shouldFollowTheOffsetToTheLastPage_withTheFilterAndTheSelectedFields() {
        var scroll = "/collections/confluence_documents/points/scroll";
        qdrant.stubFor(post(scroll).withRequestBody(equalToJson("{\"offset\": 2}", true, true)).willReturn(okJson("""
                {"result": {"points": [{"id": 2, "payload": {"documentName": "c.pdf"}}], "next_page_offset": null}}""")));
        qdrant.stubFor(post(scroll).withRequestBody(equalToJson("{\"offset\": \"8b0c\"}", true, true)).willReturn(okJson("""
                {"result": {"points": [{"id": 3}], "next_page_offset": 2}}""")));
        qdrant.stubFor(post(scroll).atPriority(10).willReturn(okJson("""
                {"result": {"points": [{"id": 1, "payload": {"documentName": "a.pdf"}}, {"id": 4, "payload": {"documentName": "b.pdf"}}],
                            "next_page_offset": "8b0c"}}""")));
        var filter = new VectorFilter(List.of(new FieldCondition("source", new MatchValue("confluence"))), List.of());

        var payloads = client().scrollPayloads("confluence_documents", filter, new PayloadSelection(List.of("documentName")));

        assertThat(payloads).extracting(payload -> payload.path("documentName").asText()).containsExactly("a.pdf", "b.pdf", "c.pdf");
        qdrant.verify(3, postRequestedFor(urlEqualTo(scroll)));
        qdrant.verify(postRequestedFor(urlEqualTo(scroll)).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "source", "match": {"value": "confluence"}}]}, "limit": 1000,
                 "with_payload": {"include": ["documentName"]}, "with_vector": false}""")));
    }

    @Test
    void scrollPayloadsById_shouldKeyEveryPointOfEveryPageById_aPointWithoutPayloadIncluded() {
        var scroll = "/collections/test_cases/points/scroll";
        qdrant.stubFor(post(scroll).withRequestBody(equalToJson("{\"offset\": 7}", true, true)).willReturn(okJson("""
                {"result": {"points": [{"id": 7}], "next_page_offset": null}}""")));
        qdrant.stubFor(post(scroll).atPriority(10).willReturn(okJson("""
                {"result": {"points": [{"id": "3d6904cb-b031-5d67-aa7c-a9565f8f75ab", "payload": {"contentHash": "h1"}},
                                       {"id": 5, "payload": {"contentHash": "h2"}}], "next_page_offset": 7}}""")));
        var filter = new VectorFilter(List.of(new FieldCondition("source", new MatchValue("test_case"))), List.of());

        var payloads = client().scrollPayloadsById("test_cases", filter, new PayloadSelection(List.of("contentHash")));

        assertThat(payloads.keySet()).containsExactly(PointId.of(UUID.fromString("3d6904cb-b031-5d67-aa7c-a9565f8f75ab")), PointId.of(5),
                PointId.of(7));
        assertThat(payloads.values()).extracting(payload -> payload.path("contentHash").asText(null)).containsExactly("h1", "h2", null);
        qdrant.verify(postRequestedFor(urlEqualTo(scroll)).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "source", "match": {"value": "test_case"}}]}, "limit": 1000,
                 "with_payload": {"include": ["contentHash"]}, "with_vector": false}""")));
    }

    @Test
    void scrollPayloadsById_shouldFail_whenTheCollectionDoesNotExist() {
        qdrant.stubFor(post("/collections/test_cases/points/scroll").willReturn(aResponse().withStatus(404)));
        var filter = new VectorFilter(List.of(), List.of());

        assertThatThrownBy(() -> client().scrollPayloadsById("test_cases", filter, PayloadSelection.WHOLE_PAYLOAD))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(404));
    }

    @Test
    void scrollPayloads_shouldFail_whenTheCollectionDoesNotExist() {
        qdrant.stubFor(post("/collections/confluence_documents/points/scroll").willReturn(aResponse().withStatus(404)));
        var filter = new VectorFilter(List.of(), List.of());

        assertThatThrownBy(() -> client().scrollPayloads("confluence_documents", filter, PayloadSelection.WHOLE_PAYLOAD))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(404));
    }

    @Test
    void upsertPayload_shouldWriteAPointWithoutVectors_andWaitForTheWrite() {
        qdrant.stubFor(put("/collections/rag_metadata/points?wait=true").willReturn(ok()));

        client().upsertPayload("rag_metadata", "29bb2c05-8f4a-5367-bf92-e1b37d7d37c9", Map.of("kind", "model-identity"));

        qdrant.verify(putRequestedFor(urlEqualTo("/collections/rag_metadata/points?wait=true")).withRequestBody(equalToJson("""
                {"points": [{"id": "29bb2c05-8f4a-5367-bf92-e1b37d7d37c9", "vector": {}, "payload": {"kind": "model-identity"}}]}""")));
    }

    @ParameterizedTest
    @ValueSource(ints = {502, 503, 504})
    void upsertPoints_shouldRetryAGatewayFailureOfAWrite_andLogTheRetryWithTheOperation(int status) {
        var points = COLLECTION + "/points?wait=true";
        qdrant.stubFor(put(points).inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(status)).willSetStateTo("recovered"));
        qdrant.stubFor(put(points).inScenario(FLAKY).whenScenarioStateIs("recovered").willReturn(ok()));
        var point = new QdrantRestClient.Point(PointId.of(1), Map.of("dense", new float[]{0.5f}), Map.of("key", "KAN-1"));

        var messages = loggedMessagesOf(HttpCalls.class, () -> client().upsertPoints("jira_issues", List.of(point)));

        qdrant.verify(2, putRequestedFor(urlEqualTo(points)));
        assertThat(messages).containsExactly(
                "Qdrant (write of 1 point(s) in jira_issues) answered with HTTP %d (attempt 1/3), retrying in 1 ms".formatted(status));
    }

    @Test
    void collectionExists_shouldRetryAConnectionReset_andFindTheListedCollection() {
        qdrant.stubFor(get("/collections").inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("recovered"));
        qdrant.stubFor(get("/collections").inScenario(FLAKY).whenScenarioStateIs("recovered")
                .willReturn(okJson("{\"result\": {\"collections\": [{\"name\": \"jira_issues\"}]}}")));

        assertThat(client().collectionExists("jira_issues")).isTrue();
        assertThat(client().collectionExists("test_cases")).isFalse();
    }

    @Test
    void collectionVectors_shouldRefuseACollectionNameThatIsNoSinglePathSegment() {
        assertThatThrownBy(() -> client().collectionVectors("../collections")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void metadataPointId_shouldBeTheNameBasedUuidThatThePythonServicesDerive() {
        assertThat(QdrantRestClient.metadataPointId("model-identity-jira_issues")).isEqualTo("29bb2c05-8f4a-5367-bf92-e1b37d7d37c9");
        assertThat(QdrantRestClient.metadataPointId("model-identity-issues")).isEqualTo("6c18e4e6-0de0-5c9a-9eab-7e90349142e7");
    }

    @Test
    void retryPolicy_shouldMakeThreeAttempts_waitingTwoToTheAttemptSecondsWithUpToHalfASecondOfJitter() {
        assertThat(QdrantRestClient.RETRY_POLICY.maxRetries()).isEqualTo(2);
        assertThat(QdrantRestClient.RETRY_POLICY.delayBeforeRetry(0)).isBetween(1_000L, 1_500L);
        assertThat(QdrantRestClient.RETRY_POLICY.delayBeforeRetry(1)).isBetween(2_000L, 2_500L);
        assertThat(QdrantRestClient.RETRY_POLICY.maxDelayMillis()).isEqualTo(30_000);
    }

    private QdrantRestClient client() {
        return new QdrantRestClient(qdrantSettings, QUICK_RETRIES);
    }
}
