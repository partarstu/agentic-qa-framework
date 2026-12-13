// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.clients.HttpCalls;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.putJson;
import static org.quaia.core.clients.HttpCalls.request;

class QdrantDoubleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final HttpCallPolicy ONCE = HttpCallPolicy.noRetries("Qdrant double");
    private static final String POINTS = "/collections/docs/points";

    private final QdrantDouble qdrant = new QdrantDouble();

    @AfterEach
    void stop() {
        qdrant.close();
    }

    @Test
    void collections_shouldBeListedAndDescribedAsCreated_andASecondCreationConflicts() throws Exception {
        put("/collections/docs", "{\"vectors\": {\"dense\": {\"size\": 3, \"distance\": \"Cosine\"}}}");
        put("/collections/rag_metadata", "{\"vectors\": {}}");

        assertThat(read(get("/collections"))).isEqualTo(JSON.readTree("""
                {"status": "ok", "result": {"collections": [{"name": "docs"}, {"name": "rag_metadata"}]}}"""));
        assertThat(read(get("/collections/rag_metadata")).path("result").path("config").path("params"))
                .isEqualTo(JSON.readTree("{\"vectors\": {}}"));
        assertThat(qdrant.collectionParams("docs"))
                .isEqualTo(JSON.readTree("{\"vectors\": {\"dense\": {\"size\": 3, \"distance\": \"Cosine\"}}}"));
        assertFailsWithStatus(409, () -> put("/collections/docs", "{\"vectors\": {}}"));
    }

    @Test
    void describe_shouldAnswerTheEmbeddingServicesDenseVector_forACollectionItDidNotCreate() throws Exception {
        assertThat(read(get("/collections/jira_issues")).path("result").path("config").path("params")).isEqualTo(JSON.readTree(
                "{\"vectors\": {\"dense\": {\"size\": %d, \"distance\": \"Cosine\"}}}".formatted(EmbeddingServiceDouble.DIMENSION)));
        assertThat(qdrant.collections()).isEmpty();
    }

    @Test
    void indexesAndPoints_shouldBeKept_andReadBackByIdWithTheirPayloads() throws Exception {
        put("/collections/docs", "{\"vectors\": {}}");
        put("/collections/docs/index?wait=true", "{\"field_name\": \"scope\", \"field_schema\": \"keyword\"}");
        put("/collections/docs/index?wait=true", "{\"field_name\": \"scope\", \"field_schema\": \"keyword\"}");
        put(POINTS + "?wait=true", """
                {"points": [{"id": 1, "vector": {}, "payload": {"kind": "a"}}, {"id": "5d417914-f4cd-59ab-9252-13cc306b3751",
                 "vector": {}, "payload": {"kind": "b"}}]}""");

        var retrieved = read(post(POINTS, "{\"ids\": [1, 99], \"with_payload\": true}"));

        assertThat(qdrant.payloadIndexes("docs")).containsExactly("scope");
        assertThat(qdrant.points("docs")).hasSize(2);
        assertThat(retrieved.path("result")).isEqualTo(JSON.readTree("[{\"id\": 1, \"payload\": {\"kind\": \"a\"}}]"));
    }

    @Test
    void scroll_shouldPageThroughTheMatchingPoints_byFieldValuesArrayElementsAndIds() throws Exception {
        put("/collections/docs", "{\"vectors\": {}}");
        put(POINTS, """
                {"points": [{"id": 1, "payload": {"spaceKey": "DEV", "folderAncestors": ["a", "a/b"]}},
                            {"id": 2, "payload": {"spaceKey": "DEV", "folderAncestors": ["a"]}},
                            {"id": 3, "payload": {"spaceKey": "OPS", "folderAncestors": ["a/b"]}}]}""");

        var firstPage = read(post(POINTS + "/scroll", """
                {"filter": {"must": [{"key": "spaceKey", "match": {"value": "DEV"}}]}, "limit": 1, "with_payload": false}"""));
        var secondPage = read(post(POINTS + "/scroll", """
                {"filter": {"must": [{"key": "spaceKey", "match": {"value": "DEV"}}]}, "limit": 1, "offset": 2}"""));
        var byAncestor = read(post(POINTS + "/scroll", """
                {"filter": {"must": [{"key": "folderAncestors", "match": {"value": "a/b"}}, {"has_id": [3]}],
                 "must_not": [{"key": "spaceKey", "match": {"any": ["DEV"]}}]}, "limit": 1000}"""));

        assertThat(firstPage.path("result")).isEqualTo(JSON.readTree("{\"points\": [{\"id\": 1}], \"next_page_offset\": 2}"));
        assertThat(secondPage.path("result").path("points").get(0).path("payload").path("spaceKey").asText()).isEqualTo("DEV");
        assertThat(secondPage.path("result").path("next_page_offset").isNull()).isTrue();
        assertThat(byAncestor.path("result").path("points")).extracting(point -> point.path("id").asInt()).containsExactly(3);
    }

    @Test
    void deleteAndSetPayload_shouldApplyToThePointsSelectedByIdOrByFilter() throws Exception {
        put("/collections/docs", "{\"vectors\": {}}");
        put(POINTS, """
                {"points": [{"id": 1, "payload": {"spaceKey": "DEV", "title": "old"}}, {"id": 2, "payload": {"spaceKey": "OPS"}},
                            {"id": 3, "payload": {"spaceKey": "DEV"}}]}""");

        post(POINTS + "/payload?wait=true", """
                {"payload": {"title": "new"}, "filter": {"must": [{"key": "spaceKey", "match": {"value": "DEV"}}]}}""");
        post(POINTS + "/delete?wait=true", "{\"points\": [2, 42]}");
        post(POINTS + "/delete?wait=true", "{\"filter\": {\"must\": [{\"has_id\": [3]}]}}");

        assertThat(qdrant.points("docs")).singleElement().satisfies(point -> {
            assertThat(point.path("id").asInt()).isEqualTo(1);
            assertThat(point.path("payload")).isEqualTo(JSON.readTree("{\"spaceKey\": \"DEV\", \"title\": \"new\"}"));
        });
    }

    @Test
    void scroll_shouldFindNoCollection_afterItWasDeleted_andAWriteToAnUnknownCollectionCreatesIt() {
        put("/collections/docs", "{\"vectors\": {}}");
        qdrant.deleteCollection("docs");

        assertFailsWithStatus(404, () -> post(POINTS + "/scroll", "{\"limit\": 1}"));

        put("/collections/rag_metadata/points?wait=true", "{\"points\": [{\"id\": 1, \"vector\": {}, \"payload\": {\"kind\": \"x\"}}]}");
        assertThat(qdrant.collections()).containsExactly("rag_metadata");
    }

    @Test
    void failQueries_shouldFailTheSearchesOfThatCollectionOnly_andStillRecordThem() {
        var search = "{\"searches\": [{\"limit\": 5}]}";
        qdrant.storePoints("confluence_documents", List.of(Map.of("pageId", "1")));
        qdrant.failQueries("sharepoint_documents", 503);

        assertFailsWithStatus(503, () -> post("/collections/sharepoint_documents/points/query/batch", search));
        var answer = read(post("/collections/confluence_documents/points/query/batch", search));

        assertThat(answer.path("result").get(0).path("points")).hasSize(1);
        assertThat(qdrant.denseQueries()).extracting(QdrantDouble.DenseQuery::collection)
                .containsExactly("sharepoint_documents", "confluence_documents");
    }

    private HttpResponse<String> get(String path) {
        return HttpCalls.send(request(qdrant.baseUrl() + path, TIMEOUT).GET().build(), ONCE);
    }

    private void put(String path, String body) {
        HttpCalls.send(putJson(request(qdrant.baseUrl() + path, TIMEOUT), readUnchecked(body)).build(), ONCE);
    }

    private HttpResponse<String> post(String path, String body) {
        return HttpCalls.send(postJson(request(qdrant.baseUrl() + path, TIMEOUT), readUnchecked(body)).build(), ONCE);
    }

    private static void assertFailsWithStatus(int status, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(status));
    }

    private static JsonNode read(HttpResponse<String> response) {
        return readUnchecked(response.body());
    }

    private static JsonNode readUnchecked(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("The test sent no JSON: %s".formatted(json), e);
        }
    }
}
