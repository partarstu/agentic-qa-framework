// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.langchain4j.data.embedding.Embedding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.TextEmbedder;
import org.quaia.core.clients.TextEmbedder.TextEmbeddings;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.HasId;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class VectorIndexTest {
    private static final RetryPolicy NO_RETRIES = new RetryPolicy(0, 0, 0);
    private static final String COLLECTION = "jira_issues";
    private static final String COLLECTION_PATH = "/collections/jira_issues";
    private static final String POINTS = COLLECTION_PATH + "/points";
    private static final String INDEX = COLLECTION_PATH + "/index";
    private static final String METADATA_POINTS = "/collections/rag_metadata/points";
    private static final String IDENTITY_ID = "29bb2c05-8f4a-5367-bf92-e1b37d7d37c9";
    private static final String MATCHING_SCHEMA =
            "{\"result\": {\"config\": {\"params\": {\"vectors\": {\"dense\": {\"size\": 3, \"distance\": \"Cosine\"}}}}}}";
    private static final String NO_COLLECTIONS = "{\"result\": {\"collections\": []}, \"status\": \"ok\"}";
    private static final String COLLECTION_LISTED = """
            {"result": {"collections": [{"name": "rag_metadata"}, {"name": "jira_issues"}]}}""";
    private static final UUID DOCUMENT_ID = UUID.fromString("5d417914-f4cd-59ab-9252-13cc306b3751");
    private static final VectorFilter SPACE_FILTER =
            new VectorFilter(List.of(new FieldCondition("spaceKey", new MatchValue("DEV"))), List.of());

    private WireMockServer qdrant;
    private AgentConfig config;
    private TextEmbedder embedder;

    @BeforeEach
    void setUp() {
        qdrant = new WireMockServer(wireMockConfig().dynamicPort());
        qdrant.start();
        config = mock(AgentConfig.class);
        when(config.qdrant()).thenReturn(new QdrantSettings(qdrant.baseUrl(),
                Optional.empty(),
                Duration.ofSeconds(5),
                COLLECTION,
                "rag_metadata",
                "confluence_documents",
                "sharepoint_documents",
                "test_cases",
                0));
        embedder = mock(TextEmbedder.class);
        answerEmbeddingsWithModel("test-model");
        qdrant.stubFor(get("/collections").willReturn(okJson(NO_COLLECTIONS)));
        qdrant.stubFor(get(COLLECTION_PATH).willReturn(okJson(MATCHING_SCHEMA)));
        qdrant.stubFor(put(COLLECTION_PATH).willReturn(okJson("{\"result\": true, \"status\": \"ok\"}")));
        qdrant.stubFor(put(urlPathEqualTo(INDEX)).willReturn(okJson("{\"result\": {\"status\": \"completed\"}}")));
        qdrant.stubFor(put(urlPathEqualTo(POINTS)).willReturn(ok()));
        qdrant.stubFor(post(METADATA_POINTS).willReturn(okJson("{\"result\": []}")));
        qdrant.stubFor(put(urlPathEqualTo(METADATA_POINTS)).willReturn(ok()));
    }

    @AfterEach
    void stopQdrant() {
        qdrant.stop();
    }

    @Test
    void ensureCollection_shouldCreateTheNamedDenseVectorOfTheModelsSize_withItsIndexes_andRecordTheModel() {
        var messages = loggedMessagesOf(VectorIndex.class, () -> vectorIndex(64).ensureCollection(COLLECTION));

        verify(embedder).embedDocuments(List.of("test"));
        qdrant.verify(putRequestedFor(urlEqualTo(COLLECTION_PATH)).withRequestBody(equalToJson("""
                {"vectors": {"dense": {"size": 3, "distance": "Cosine"}}}""")));
        for (var field : List.of("projectKey", "issueType", "status")) {
            qdrant.verify(putRequestedFor(urlEqualTo(INDEX + "?wait=true"))
                    .withRequestBody(equalToJson("{\"field_name\": \"%s\", \"field_schema\": \"keyword\"}".formatted(field))));
        }
        qdrant.verify(putRequestedFor(urlEqualTo(METADATA_POINTS + "?wait=true")).withRequestBody(equalToJson("""
                {"points": [{"id": "%s", "vector": {},
                             "payload": {"kind": "model-identity", "collection": "jira_issues", "model": "test-model"}}]}"""
                .formatted(IDENTITY_ID))));
        assertThat(messages).containsExactly("Created collection jira_issues with a named dense(3) vector.");
    }

    @Test
    void ensureCollection_shouldLogEveryCreatedPayloadIndex() {
        var messages = loggedMessagesOf(PayloadIndexes.class, () -> vectorIndex(64).ensureCollection(COLLECTION));

        assertThat(messages).containsExactly("Created payload index on projectKey in jira_issues.",
                "Created payload index on issueType in jira_issues.", "Created payload index on status in jira_issues.");
    }

    @Test
    void ensureCollection_shouldCheckAnExistingCollectionAndEnsureItsIndexes_withoutCreatingItOrRecordingTheModel() {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));

        vectorIndex(64).ensureCollection(COLLECTION);

        qdrant.verify(getRequestedFor(urlEqualTo(COLLECTION_PATH)));
        qdrant.verify(3, putRequestedFor(urlPathEqualTo(INDEX)));
        qdrant.verify(0, putRequestedFor(urlEqualTo(COLLECTION_PATH)));
        qdrant.verify(0, putRequestedFor(urlPathEqualTo(METADATA_POINTS)));
    }

    @Test
    void ensureCollection_shouldRefuseAnExistingCollectionWhoseVectorsDoNotFitTheModel_beforeTouchingItsIndexes() {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));
        qdrant.stubFor(get(COLLECTION_PATH).willReturn(okJson("""
                {"result": {"config": {"params": {"vectors": {"dense": {"size": 768, "distance": "Cosine"}}}}}}""")));

        assertThatThrownBy(() -> vectorIndex(64).ensureCollection(COLLECTION)).isInstanceOf(IllegalStateException.class)
                .hasMessage("""
                        Collection 'jira_issues' does not match the active embedding mode (named dense vector 'dense' of size 3 \
                        with cosine distance only): the dense vector has size 768 instead of 3. Recreate the collection and resync \
                        its source to migrate.""");
        qdrant.verify(0, putRequestedFor(urlPathEqualTo(INDEX)));
    }

    @Test
    void ensureCollection_shouldEnsureACollectionOnlyOnce_inOneRun() {
        var index = vectorIndex(64);

        index.ensureCollection(COLLECTION);
        index.ensureCollection(COLLECTION);
        index.upsert(COLLECTION, List.of(record(PointId.of(1), "text")));

        qdrant.verify(1, getRequestedFor(urlEqualTo("/collections")));
        qdrant.verify(1, putRequestedFor(urlEqualTo(COLLECTION_PATH)));
        verify(embedder, times(1)).embedDocuments(List.of("test"));
    }

    @Test
    void ensureCollection_shouldCreateTheCollectionAgainInTheNextRun_whenItWasDeletedBetweenTwoRuns() {
        vectorIndex(64).ensureCollection(COLLECTION);

        vectorIndex(64).ensureCollection(COLLECTION);

        qdrant.verify(2, getRequestedFor(urlEqualTo("/collections")));
        qdrant.verify(2, putRequestedFor(urlEqualTo(COLLECTION_PATH)));
    }

    @Test
    void ensureCollection_shouldAcceptACollectionAndIndexesCreatedConcurrently_andStillRecordTheModel() {
        qdrant.stubFor(put(COLLECTION_PATH).willReturn(aResponse().withStatus(409)
                .withBody("{\"status\": {\"error\": \"Wrong input: Collection `jira_issues` already exists!\"}}")));
        qdrant.stubFor(put(urlPathEqualTo(INDEX)).willReturn(aResponse().withStatus(409)));

        var messages = loggedMessagesOf(QdrantRestClient.class, () -> vectorIndex(64).ensureCollection(COLLECTION));

        assertThat(messages).containsExactly("Collection jira_issues already exists (race condition handled).",
                "Payload index on projectKey in jira_issues already exists.", "Payload index on issueType in jira_issues already exists.",
                "Payload index on status in jira_issues already exists.");
        qdrant.verify(1, putRequestedFor(urlPathEqualTo(METADATA_POINTS)));
    }

    @Test
    void ensureCollection_shouldFail_whenQdrantRefusesTheCreationForAnotherReason() {
        qdrant.stubFor(put(COLLECTION_PATH).willReturn(aResponse().withStatus(400)));

        assertThatThrownBy(() -> vectorIndex(64).ensureCollection(COLLECTION))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
        qdrant.verify(0, putRequestedFor(urlPathEqualTo(INDEX)));
    }

    @Test
    void ensureCollection_shouldEnsureNoPayloadIndex_forACollectionThatIsNotConfigured() {
        qdrant.stubFor(put("/collections/other").willReturn(okJson("{\"result\": true}")));

        vectorIndex(64).ensureCollection("other");

        qdrant.verify(putRequestedFor(urlEqualTo("/collections/other")));
        qdrant.verify(0, putRequestedFor(urlPathEqualTo("/collections/other/index")));
    }

    @Test
    void upsert_shouldWriteTheRecordsInBatchesOfTheConfiguredSize_eachBatchEmbeddedInOneCall() {
        var records = IntStream.range(0, 5).mapToObj(index -> record(PointId.of(index + 1), "text %d".formatted(index))).toList();

        var messages = loggedMessagesOf(VectorIndex.class, () -> vectorIndex(2).upsert(COLLECTION, records));

        InOrder embedding = inOrder(embedder);
        embedding.verify(embedder).embedDocuments(List.of("test"));
        embedding.verify(embedder).embedDocuments(List.of("text 0", "text 1"));
        embedding.verify(embedder).embedDocuments(List.of("text 2", "text 3"));
        embedding.verify(embedder).embedDocuments(List.of("text 4"));
        qdrant.verify(3, putRequestedFor(urlEqualTo(POINTS + "?wait=true")));
        qdrant.verify(putRequestedFor(urlEqualTo(POINTS + "?wait=true")).withRequestBody(equalToJson("""
                {"points": [{"id": 1, "vector": {"dense": [0.1, 0.2, 0.3]}, "payload": {"key": "text 0"}},
                            {"id": 2, "vector": {"dense": [0.1, 0.2, 0.3]}, "payload": {"key": "text 1"}}]}""")));
        assertThat(messages).contains("Upserted batch of 2 point(s) to collection jira_issues",
                "Upserted batch of 1 point(s) to collection jira_issues");
    }

    @Test
    void upsert_shouldWriteAUuidIdAsAString_andThePayloadAsJson() {
        vectorIndex(64).upsert(COLLECTION, List.of(new IndexedRecord(PointId.of(DOCUMENT_ID), "body", Map.of("pageId", "42"))));

        qdrant.verify(putRequestedFor(urlEqualTo(POINTS + "?wait=true")).withRequestBody(equalToJson("""
                {"points": [{"id": "5d417914-f4cd-59ab-9252-13cc306b3751", "vector": {"dense": [0.1, 0.2, 0.3]},
                             "payload": {"pageId": "42"}}]}""")));
    }

    @Test
    void upsert_shouldRunTheCheckBeforeEachBatchIsEmbedded_afterEnsuringTheCollection() {
        var records = IntStream.range(0, 3).mapToObj(index -> record(PointId.of(index + 1), "text %d".formatted(index))).toList();
        var checks = new AtomicInteger();
        var embeddedBeforeEachCheck = new ArrayList<Integer>();
        Runnable check = () -> {
            checks.incrementAndGet();
            embeddedBeforeEachCheck.add(mockingDetails(embedder).getInvocations().size());
        };

        vectorIndex(2).upsert(COLLECTION, records, check);

        assertThat(checks).hasValue(2);
        assertThat(embeddedBeforeEachCheck).containsExactly(1, 2);
        qdrant.verify(2, putRequestedFor(urlEqualTo(POINTS + "?wait=true")));
    }

    @Test
    void upsert_shouldStopBeforeTheBatch_whenItsCheckFails() {
        var records = IntStream.range(0, 3).mapToObj(index -> record(PointId.of(index + 1), "text %d".formatted(index))).toList();
        var checks = new AtomicInteger();
        Runnable check = () -> {
            if (checks.incrementAndGet() == 2) {
                throw new IllegalStateException("taken over");
            }
        };

        assertThatThrownBy(() -> vectorIndex(2).upsert(COLLECTION, records, check)).hasMessage("taken over");

        verify(embedder, never()).embedDocuments(List.of("text 2"));
        qdrant.verify(1, putRequestedFor(urlEqualTo(POINTS + "?wait=true")));
    }

    @Test
    void upsert_shouldDoNothing_whenThereAreNoRecords() {
        var checks = new AtomicInteger();

        vectorIndex(64).upsert(COLLECTION, List.of(), checks::incrementAndGet);

        qdrant.verify(0, anyRequestedFor(anyUrl()));
        verify(embedder, never()).embedDocuments(anyList());
        assertThat(checks).hasValue(0);
    }

    @Test
    void upsert_shouldWriteNothing_whenTheCollectionHoldsVectorsOfAnotherModel() {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));
        qdrant.stubFor(post(METADATA_POINTS).willReturn(okJson("""
                {"result": [{"id": "%s", "payload": {"kind": "model-identity", "collection": "jira_issues", "model": "old-model"}}]}"""
                .formatted(IDENTITY_ID))));

        assertThatThrownBy(() -> vectorIndex(64).upsert(COLLECTION, List.of(record(PointId.of(1), "text"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("""
                        Collection 'jira_issues' holds vectors from model 'old-model', but the embedding service now uses \
                        'test-model'. Recreate the collection and reset its sync state to re-ingest.""");
        qdrant.verify(0, putRequestedFor(urlPathEqualTo(POINTS)));
    }

    @Test
    void upsert_shouldClaimAnExistingCollection_whenNoModelIsRecordedForIt() {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));

        vectorIndex(64).upsert(COLLECTION, List.of(record(PointId.of(1), "text")));

        qdrant.verify(postRequestedFor(urlEqualTo(METADATA_POINTS)).withRequestBody(matchingJsonPath("$.ids[0]", equalTo(IDENTITY_ID))));
        qdrant.verify(putRequestedFor(urlPathEqualTo(METADATA_POINTS))
                .withRequestBody(matchingJsonPath("$.points[0].payload.model", equalTo("test-model"))));
        qdrant.verify(1, putRequestedFor(urlPathEqualTo(POINTS)));
    }

    @Test
    void deleteByIds_shouldDeleteThePointsWithTheseIds_andWaitForTheDeletion() {
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/delete")).willReturn(ok()));

        var messages = loggedMessagesOf(VectorIndex.class,
                () -> vectorIndex(64).deleteByIds(COLLECTION, List.of(PointId.of(1), PointId.of(DOCUMENT_ID))));

        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/delete?wait=true")).withRequestBody(equalToJson("""
                {"points": [1, "5d417914-f4cd-59ab-9252-13cc306b3751"]}""")));
        assertThat(messages).containsExactly("Deleted the points [1, 5d417914-f4cd-59ab-9252-13cc306b3751] from collection jira_issues");
    }

    @Test
    void deleteByFilter_shouldDeleteEveryPointMatchingTheFilter_withAnIdConditionNextToTheFieldConditions() {
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/delete")).willReturn(ok()));
        var filter = new VectorFilter(List.of(new HasId(List.of(PointId.of(DOCUMENT_ID))),
                new FieldCondition("spaceKey", new MatchValue("DEV"))), List.of());

        var messages = loggedMessagesOf(VectorIndex.class, () -> vectorIndex(64).deleteByFilter(COLLECTION, filter));

        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/delete?wait=true")).withRequestBody(equalToJson("""
                {"filter": {"must": [{"has_id": ["5d417914-f4cd-59ab-9252-13cc306b3751"]},
                                     {"key": "spaceKey", "match": {"value": "DEV"}}]}}""")));
        assertThat(messages).containsExactly("Deleted points matching filter from collection jira_issues");
    }

    @Test
    void setPayload_shouldUpdateThePayloadOfThePointsWithTheseIds_withoutEmbedding() {
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/payload")).willReturn(ok()));

        var messages = loggedMessagesOf(VectorIndex.class,
                () -> vectorIndex(64).setPayload(COLLECTION, Map.of("title", "renamed"), List.of(PointId.of(1), PointId.of(2))));

        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/payload?wait=true")).withRequestBody(equalToJson("""
                {"payload": {"title": "renamed"}, "points": [1, 2]}""")));
        assertThat(messages).containsExactly("Updated payload on 2 point(s) in jira_issues");
        verify(embedder, never()).embedDocuments(anyList());
    }

    @Test
    void setPayload_shouldUpdateThePayloadOfEveryPointMatchingTheFilter() {
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/payload")).willReturn(ok()));

        var messages = loggedMessagesOf(VectorIndex.class,
                () -> vectorIndex(64).setPayload(COLLECTION, Map.of("title", "renamed"), SPACE_FILTER));

        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/payload?wait=true")).withRequestBody(equalToJson("""
                {"payload": {"title": "renamed"}, "filter": {"must": [{"key": "spaceKey", "match": {"value": "DEV"}}]}}""")));
        assertThat(messages).containsExactly("Updated payload on filtered point(s) in jira_issues");
    }

    @Test
    void hasPoints_shouldBeFalseWithoutScrolling_whenTheCollectionIsMissing() {
        assertThat(vectorIndex(64).hasPoints(COLLECTION, SPACE_FILTER)).isFalse();

        qdrant.verify(0, postRequestedFor(urlPathEqualTo(POINTS + "/scroll")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"[] | false", "[{\"id\": 7}] | true"})
    void hasPoints_shouldScrollOnePointWithoutPayload_matchingTheFilter(String storedPoints, boolean expected) {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/scroll")).willReturn(okJson("""
                {"result": {"points": %s, "next_page_offset": null}}""".formatted(storedPoints))));

        assertThat(vectorIndex(64).hasPoints(COLLECTION, SPACE_FILTER)).isEqualTo(expected);

        qdrant.verify(1, postRequestedFor(urlPathEqualTo(POINTS + "/scroll")));
        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/scroll")).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "spaceKey", "match": {"value": "DEV"}}]}, "limit": 1, "with_payload": false,
                 "with_vector": false}""")));
    }

    @Test
    void scrollIdsByProject_shouldBeEmptyWithoutScrolling_whenTheCollectionIsMissing() {
        assertThat(vectorIndex(64).scrollIdsByProject(COLLECTION, "KAN")).isEmpty();

        qdrant.verify(0, postRequestedFor(urlPathEqualTo(POINTS + "/scroll")));
    }

    @Test
    void scrollIdsByProject_shouldReadTheIdsOfEveryPageOfTheProjectsPoints_withoutPayloads() {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/scroll")).atPriority(5).willReturn(okJson("""
                {"result": {"points": [{"id": 10001}, {"id": 10002}], "next_page_offset": 10003}}""")));
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/scroll")).atPriority(1)
                .withRequestBody(matchingJsonPath("$.offset", equalTo("10003")))
                .willReturn(okJson("{\"result\": {\"points\": [{\"id\": 10003}], \"next_page_offset\": null}}")));

        var ids = vectorIndex(64).scrollIdsByProject(COLLECTION, "KAN");

        assertThat(ids).containsExactly(PointId.of(10001), PointId.of(10002), PointId.of(10003));
        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/scroll")).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "projectKey", "match": {"value": "KAN"}}]}, "limit": 1000, "with_payload": false,
                 "with_vector": false}""")));
    }

    @Test
    void constructor_shouldRefuseAnUpsertBatchSizeBelowOne() {
        assertThatThrownBy(() -> vectorIndex(0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("QDRANT_UPSERT_BATCH_SIZE must be at least 1, but is 0");
    }

    private VectorIndex vectorIndex(int upsertBatchSize) {
        var client = new QdrantRestClient(config.qdrant(), NO_RETRIES);
        return new VectorIndex(embedder, client, "rag_metadata", new PayloadIndexes(client, config.qdrant()), upsertBatchSize);
    }

    private static IndexedRecord record(PointId id, String text) {
        return new IndexedRecord(id, text, Map.of("key", text));
    }

    private void answerEmbeddingsWithModel(String model) {
        when(embedder.embedDocuments(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            var embeddings = texts.stream().map(_ -> Embedding.from(new float[]{0.1f, 0.2f, 0.3f})).toList();
            return new TextEmbeddings(embeddings, model);
        });
    }
}
