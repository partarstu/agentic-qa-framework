// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.EmbeddingServiceSettings;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class VectorSearchTest {
    private static final RetryPolicy NO_RETRIES = new RetryPolicy(0, 0, 0);
    private static final String COLLECTION = "/collections/jira_issues";
    private static final String QUERY_BATCH = COLLECTION + "/points/query/batch";
    private static final String METADATA_POINTS = "/collections/rag_metadata/points";
    private static final String IDENTITY_ID = "29bb2c05-8f4a-5367-bf92-e1b37d7d37c9";
    private static final String MATCHING_SCHEMA = "{\"result\": {\"config\": {\"params\": {\"vectors\": {\"dense\": {\"size\": 3, \"distance\": \"Cosine\"}}}}}}";
    private static final String NO_HITS = "{\"result\": [{\"points\": []}, {\"points\": []}]}";
    private static final String MISMATCH_START = "Collection 'jira_issues' does not match the active embedding mode " +
            "(named dense vector 'dense' of size 3 with cosine distance only): ";

    private WireMockServer server;
    private AgentConfig config;

    @BeforeEach
    void setUp() {
        server = new WireMockServer(wireMockConfig().dynamicPort());
        server.start();
        config = mock(AgentConfig.class);
        when(config.qdrant()).thenReturn(new QdrantSettings(server.baseUrl(),
                Optional.empty(),
                Duration.ofSeconds(5),
                null,
                null,
                null,
                null,
                null,
                0));
        when(config.embeddingService()).thenReturn(new EmbeddingServiceSettings(Optional.of(server.baseUrl()),
                Duration.ofSeconds(5),
                1,
                Duration.ofMillis(1),
                32));
        when(config.getInternalServiceApiKey()).thenReturn(Optional.empty());
        stubEmbeddings("/embed-query-text", "test-model");
        stubEmbeddings("/embed-document-text", "test-model");
        server.stubFor(get(COLLECTION).willReturn(okJson(MATCHING_SCHEMA)));
        server.stubFor(post(METADATA_POINTS).willReturn(okJson("{\"result\": []}")));
        server.stubFor(put(urlPathEqualTo(METADATA_POINTS)).willReturn(ok()));
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    @Test
    void search_shouldEmbedTheTextsAsQueriesInOneCall_andSendOneSearchPerTextInOneBatch() {
        server.stubFor(post(QUERY_BATCH).willReturn(okJson(NO_HITS)));
        var filter = new VectorFilter(List.of(new FieldCondition("issueType", new MatchValue("Bug"))), List.of());

        search(new VectorQuery("jira_issues", List.of("first", "second"), filter, 7, 0.5, false));

        server.verify(1, postRequestedFor(urlEqualTo("/embed-query-text")));
        server.verify(postRequestedFor(urlEqualTo(QUERY_BATCH)).withRequestBody(equalToJson("""
                {"searches": [
                  {"query": [0.1, 0.2, 0.3], "using": "dense", "limit": 7, "score_threshold": 0.5, "with_payload": true,
                   "filter": {"must": [{"key": "issueType", "match": {"value": "Bug"}}]}},
                  {"query": [0.1, 0.2, 0.3], "using": "dense", "limit": 7, "score_threshold": 0.5, "with_payload": true,
                   "filter": {"must": [{"key": "issueType", "match": {"value": "Bug"}}]}}]}""")));
    }

    @Test
    void search_shouldEmbedTheTextsLikeTheStoredItems_whenTheQueryProbesForDuplicates() {
        server.stubFor(post(QUERY_BATCH).willReturn(okJson("{\"result\": [{\"points\": []}]}")));

        search(new VectorQuery("jira_issues", List.of("incident text"), null, 5, null, true));

        server.verify(1, postRequestedFor(urlEqualTo("/embed-document-text")));
        server.verify(0, postRequestedFor(urlEqualTo("/embed-query-text")));
    }

    @Test
    void search_shouldMergeTheHitsOfAllTextsByTheirBestScorePerPoint_bestFirst_cutToTheLimit() {
        server.stubFor(post(QUERY_BATCH).willReturn(okJson("""
                {"result": [
                  {"points": [{"id": "a", "score": 0.9}, {"id": "b", "score": 0.6}, {"id": "c", "score": 0.55}]},
                  {"points": [{"id": "b", "score": 0.8}, {"id": "d", "score": 0.7}]}]}""")));

        var hits = search(new VectorQuery("jira_issues", List.of("first", "second"), null, 3, null, false));

        assertThat(hits).extracting(ScoredPoint::id, ScoredPoint::score).containsExactly(tuple("a", 0.9), tuple("b", 0.8), tuple("d", 0.7));
    }

    @Test
    void search_shouldValidateTheCollectionOnlyOnce() {
        server.stubFor(post(QUERY_BATCH).willReturn(okJson("{\"result\": [{\"points\": []}]}")));
        var vectorSearch = vectorSearch();

        vectorSearch.search(query("first"));
        vectorSearch.search(query("second"));

        server.verify(1, getRequestedFor(urlEqualTo(COLLECTION)));
    }

    static Stream<Arguments> schemaMismatches() {
        return Stream.of(
                arguments("{\"size\": 3, \"distance\": \"Cosine\"}", null, "the named dense vector 'dense' is missing"),
                arguments("{\"dense\": {\"size\": 768, \"distance\": \"Cosine\"}}", null, "the dense vector has size 768 instead of 3"),
                arguments("{\"dense\": {\"size\": 3, \"distance\": \"Dot\"}}", null, "the dense vector uses Dot distance instead of cosine"),
                arguments("{\"dense\": {\"size\": 3, \"distance\": \"Cosine\"}}", "{\"sparse\": {}, \"bm25\": {}}",
                        "it still has the sparse vector(s) ['bm25', 'sparse'] of the former hybrid mode"));
    }

    @ParameterizedTest
    @MethodSource("schemaMismatches")
    void search_shouldFailBeforeQuerying_namingTheCollectionTheModeAndTheProblem_whenTheVectorsDoNotFit(String vectors, String sparse,
                                                                                                         String problem) {
        stubSchema(vectors, sparse);

        assertThatThrownBy(() -> search(query("text")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(MISMATCH_START + problem + ". Recreate the collection and resync its source to migrate.");
        server.verify(0, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void search_shouldReportEveryProblemAtOnce() {
        stubSchema("{\"dense\": {\"size\": 5, \"distance\": \"Euclid\"}}", "{\"sparse\": {}}");

        assertThatThrownBy(() -> search(query("text")))
                .hasMessageContaining("the dense vector has size 5 instead of 3; the dense vector uses Euclid distance instead of cosine; " +
                        "it still has the sparse vector(s) ['sparse'] of the former hybrid mode");
    }

    @Test
    void search_shouldFindNothingAndWarn_whenTheCollectionDoesNotExistYet() {
        server.stubFor(get(COLLECTION).willReturn(notFound()));

        var messages = loggedMessagesOf(VectorSearch.class, () -> assertThat(search(query("text"))).isEmpty());

        assertThat(messages).contains("Collection jira_issues does not exist yet in DB.");
        server.verify(0, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void search_shouldFindNothing_whenTheSearchItselfFindsNoCollection() {
        server.stubFor(post(QUERY_BATCH).willReturn(notFound()));

        assertThat(search(query("text"))).isEmpty();
    }

    @Test
    void search_shouldFindNothing_whenTheMetadataCollectionDoesNotExistYet() {
        server.stubFor(post(METADATA_POINTS).willReturn(notFound()));

        assertThat(search(query("text"))).isEmpty();
        server.verify(0, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void search_shouldPropagateEveryOtherError_includingA404OfTheEmbeddingService() {
        server.stubFor(post("/embed-query-text").willReturn(notFound()));

        assertThatThrownBy(() -> search(query("text")))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(404));
        server.verify(0, getRequestedFor(urlEqualTo(COLLECTION)));
    }

    @Test
    void search_shouldPropagateAServerErrorOfTheSearch() {
        server.stubFor(post(QUERY_BATCH).willReturn(aResponse().withStatus(500)));

        assertThatThrownBy(() -> search(query("text")))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(500));
    }

    @Test
    void search_shouldClaimAnUnclaimedCollectionForTheModel_underTheNameBasedPointId() {
        server.stubFor(post(QUERY_BATCH).willReturn(okJson("{\"result\": [{\"points\": []}]}")));

        search(query("text"));

        server.verify(postRequestedFor(urlEqualTo(METADATA_POINTS)).withRequestBody(equalToJson("""
                {"ids": ["%s"], "with_payload": true}""".formatted(IDENTITY_ID))));
        server.verify(putRequestedFor(urlEqualTo(METADATA_POINTS + "?wait=true")).withRequestBody(equalToJson("""
                {"points": [{"id": "%s", "vector": {},
                             "payload": {"kind": "model-identity", "collection": "jira_issues", "model": "test-model"}}]}"""
                .formatted(IDENTITY_ID))));
    }

    @Test
    void search_shouldWriteNoIdentity_whenTheCollectionIsClaimedByTheSameModel() {
        stubStoredModel("test-model");
        server.stubFor(post(QUERY_BATCH).willReturn(okJson("{\"result\": [{\"points\": []}]}")));

        search(query("text"));

        server.verify(0, putRequestedFor(urlPathEqualTo(METADATA_POINTS)));
        server.verify(1, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void search_shouldRefuse_whenTheCollectionHoldsVectorsOfAnotherModel() {
        stubStoredModel("old-model");

        assertThatThrownBy(() -> search(query("text")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Collection 'jira_issues' holds vectors from model 'old-model', but the embedding service now uses " +
                        "'test-model'. Recreate the collection and reset its sync state to re-ingest.");
        server.verify(0, postRequestedFor(urlEqualTo(QUERY_BATCH)));
    }

    @Test
    void search_shouldNotCheckTheIdentity_whenTheSearchedCollectionIsTheMetadataCollection() {
        server.stubFor(get("/collections/rag_metadata").willReturn(okJson(MATCHING_SCHEMA)));
        server.stubFor(post("/collections/rag_metadata/points/query/batch").willReturn(okJson("{\"result\": [{\"points\": []}]}")));

        search(new VectorQuery("rag_metadata", List.of("text"), null, 5, null, false));

        server.verify(0, postRequestedFor(urlEqualTo(METADATA_POINTS)));
    }

    @Test
    void search_shouldLogItsStartWithTheTextCountAndTheLimit() {
        server.stubFor(post(QUERY_BATCH).willReturn(okJson(NO_HITS)));

        var messages = loggedMessagesOf(VectorSearch.class,
                () -> search(new VectorQuery("jira_issues", List.of("first", "second"), null, 3, null, false)));

        assertThat(messages).containsExactly("Starting dense search in 'jira_issues' with 2 query text(s) (limit 3)...");
    }

    @Test
    void search_shouldAskForTheNamedPayloadFieldsOnly_whenTheQueryNamesThem() {
        server.stubFor(post(QUERY_BATCH).willReturn(okJson("{\"result\": [{\"points\": []}]}")));

        search(new VectorQuery("jira_issues", List.of("text"), null, 5, 0.64, false, List.of("source", "text")));

        server.verify(postRequestedFor(urlEqualTo(QUERY_BATCH)).withRequestBody(equalToJson("""
                {"searches": [{"query": [0.1, 0.2, 0.3], "using": "dense", "limit": 5, "score_threshold": 0.64,
                               "with_payload": {"include": ["source", "text"]}}]}""")));
    }

    @Test
    void scrollPayloadsById_shouldReadThePayloadOfEveryMatchingPointByItsId_withoutEmbeddingAnything() {
        server.stubFor(post(COLLECTION + "/points/scroll").willReturn(okJson("""
                {"result": {"points": [{"id": 4, "payload": {"indexedAt": "2026-01-01T00:00:00+00:00"}}], "next_page_offset": null}}""")));
        var filter = new VectorFilter(List.of(new FieldCondition("source", new MatchValue("test_case"))), List.of());

        var payloads = vectorSearch().scrollPayloadsById("jira_issues", filter, List.of("indexedAt"));

        assertThat(payloads).containsOnlyKeys(PointId.of(4));
        assertThat(payloads.get(PointId.of(4)).path("indexedAt").asText()).isEqualTo("2026-01-01T00:00:00+00:00");
        server.verify(postRequestedFor(urlEqualTo(COLLECTION + "/points/scroll")).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "source", "match": {"value": "test_case"}}]}, "limit": 1000,
                 "with_payload": {"include": ["indexedAt"]}, "with_vector": false}""")));
        server.verify(0, postRequestedFor(urlEqualTo("/embed-query-text")));
    }

    @Test
    void scrollPayloads_shouldReadThePayloadsOfEveryMatchingPoint_withoutEmbeddingAnything() {
        server.stubFor(post(COLLECTION + "/points/scroll").willReturn(okJson("""
                {"result": {"points": [{"id": 1, "payload": {"documentName": "spec.pdf"}}], "next_page_offset": null}}""")));
        var filter = new VectorFilter(List.of(new FieldCondition("source", new MatchValue("confluence"))), List.of());

        var payloads = vectorSearch().scrollPayloads("jira_issues", filter, List.of("documentName"));

        assertThat(payloads).singleElement().satisfies(payload -> assertThat(payload.path("documentName").asText()).isEqualTo("spec.pdf"));
        server.verify(postRequestedFor(urlEqualTo(COLLECTION + "/points/scroll")).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "source", "match": {"value": "confluence"}}]}, "limit": 1000,
                 "with_payload": {"include": ["documentName"]}, "with_vector": false}""")));
        server.verify(0, postRequestedFor(urlEqualTo("/embed-query-text")));
    }

    @Test
    void scrollPayloads_shouldReadNothingAndWarn_whenTheCollectionDoesNotExistYet() {
        server.stubFor(post(COLLECTION + "/points/scroll").willReturn(notFound()));
        var filter = new VectorFilter(List.of(), List.of());

        var messages = loggedMessagesOf(VectorSearch.class,
                () -> assertThat(vectorSearch().scrollPayloads("jira_issues", filter, List.of("documentName"))).isEmpty());

        assertThat(messages).contains("Collection jira_issues does not exist yet in DB.");
    }

    @Test
    void scrollPayloads_shouldFail_whenQdrantFailsOtherwise() {
        server.stubFor(post(COLLECTION + "/points/scroll").willReturn(aResponse().withStatus(500)));
        var filter = new VectorFilter(List.of(), List.of());

        assertThatThrownBy(() -> vectorSearch().scrollPayloads("jira_issues", filter, List.of("documentName")))
                .isInstanceOfSatisfying(HttpCallException.class, failure -> assertThat(failure.statusCode()).hasValue(500));
    }

    @Test
    void retrievePayloads_shouldReadTheWholePayloadsOfThePointsByTheirIds() {
        server.stubFor(post(COLLECTION + "/points").willReturn(okJson("{\"result\": [{\"id\": \"p-1\", \"payload\": {\"image\": \"cG5n\"}}]}")));

        var payloads = vectorSearch().retrievePayloads("jira_issues", List.of("p-1", "p-2"));

        assertThat(payloads).containsOnlyKeys("p-1");
        server.verify(postRequestedFor(urlEqualTo(COLLECTION + "/points"))
                .withRequestBody(equalToJson("{\"ids\": [\"p-1\", \"p-2\"], \"with_payload\": true}")));
    }

    @Test
    void vectorQuery_shouldRefuseASearchWithoutTextsOrWithoutALimit() {
        assertThatThrownBy(() -> new VectorQuery("jira_issues", List.of(), null, 5, null, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VectorQuery("jira_issues", List.of("text"), null, 0, null, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void vectorQuery_shouldAskForTheWholePayload_whenItNamesNoField() {
        assertThat(new VectorQuery("jira_issues", List.of("text"), null, 5, null, false).payloadFields()).isEmpty();
    }

    private List<ScoredPoint> search(VectorQuery query) {
        return vectorSearch().search(query);
    }

    private VectorSearch vectorSearch() {
        return new VectorSearch(new EmbeddingServiceModel(config), new QdrantRestClient(config.qdrant(), NO_RETRIES), "rag_metadata");
    }

    private static VectorQuery query(String text) {
        return new VectorQuery("jira_issues", List.of(text), null, 5, null, false);
    }

    private void stubEmbeddings(String endpoint, String model) {
        server.stubFor(post(endpoint).atPriority(1).withRequestBody(matchingJsonPath("$.texts[1]")).willReturn(okJson("""
                {"model": "%s", "embeddings": [{"dense": [0.1, 0.2, 0.3]}, {"dense": [0.1, 0.2, 0.3]}]}""".formatted(model))));
        server.stubFor(post(endpoint).atPriority(5)
                .willReturn(okJson("{\"model\": \"%s\", \"embeddings\": [{\"dense\": [0.1, 0.2, 0.3]}]}".formatted(model))));
    }

    private void stubSchema(String vectors, String sparse) {
        var sparsePart = sparse == null ? "" : ", \"sparse_vectors\": " + sparse;
        server.stubFor(get(COLLECTION).willReturn(okJson("{\"result\": {\"config\": {\"params\": {\"vectors\": %s%s}}}}"
                .formatted(vectors, sparsePart))));
    }

    private void stubStoredModel(String model) {
        server.stubFor(post(METADATA_POINTS).willReturn(okJson("""
                {"result": [{"id": "%s", "payload": {"kind": "model-identity", "collection": "jira_issues", "model": "%s"}}]}"""
                .formatted(IDENTITY_ID, model))));
    }
}
