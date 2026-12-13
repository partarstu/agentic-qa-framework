// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorFilter.RangeCondition;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class MetadataRecordsTest {
    private static final RetryPolicy NO_RETRIES = new RetryPolicy(0, 0, 0);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COLLECTION_PATH = "/collections/rag_metadata";
    private static final String POINTS = COLLECTION_PATH + "/points";
    private static final String NO_COLLECTIONS = "{\"result\": {\"collections\": [{\"name\": \"jira_issues\"}]}}";
    private static final String COLLECTION_LISTED = "{\"result\": {\"collections\": [{\"name\": \"rag_metadata\"}]}}";
    private static final String STATE_POINT_ID = QdrantRestClient.metadataPointId("state-1");

    private WireMockServer qdrant;
    private AgentConfig config;

    @BeforeEach
    void setUp() {
        qdrant = new WireMockServer(wireMockConfig().dynamicPort());
        qdrant.start();
        config = mock(AgentConfig.class);
        when(config.qdrant()).thenReturn(new QdrantSettings(qdrant.baseUrl(),
                Optional.empty(),
                Duration.ofSeconds(5),
                "jira_issues",
                "rag_metadata",
                "confluence_documents",
                "sharepoint_documents",
                "test_cases",
                0));
        qdrant.stubFor(get("/collections").willReturn(okJson(NO_COLLECTIONS)));
        qdrant.stubFor(put(COLLECTION_PATH).willReturn(okJson("{\"result\": true}")));
        qdrant.stubFor(put(urlPathEqualTo(COLLECTION_PATH + "/index")).willReturn(ok()));
        qdrant.stubFor(put(urlPathEqualTo(POINTS)).willReturn(ok()));
        qdrant.stubFor(post(POINTS).willReturn(okJson("{\"result\": []}")));
        qdrant.stubFor(post(POINTS + "/scroll").willReturn(okJson("{\"result\": {\"points\": [], \"next_page_offset\": null}}")));
    }

    @AfterEach
    void stopQdrant() {
        qdrant.stop();
    }

    @Test
    void write_shouldCreateTheMissingCollectionWithoutVectors_andItsIndexes_beforeWritingTheRecordWithoutAVector() {
        var messages = loggedMessagesOf(MetadataRecords.class, () -> records().write("state-1", Map.of("kind", "sync-state")));

        qdrant.verify(putRequestedFor(urlEqualTo(COLLECTION_PATH)).withRequestBody(equalToJson("{\"vectors\": {}}")));
        qdrant.verify(putRequestedFor(urlEqualTo(COLLECTION_PATH + "/index?wait=true"))
                .withRequestBody(equalToJson("{\"field_name\": \"scope\", \"field_schema\": \"keyword\"}")));
        qdrant.verify(putRequestedFor(urlEqualTo(COLLECTION_PATH + "/index?wait=true"))
                .withRequestBody(equalToJson("{\"field_name\": \"kind\", \"field_schema\": \"keyword\"}")));
        qdrant.verify(putRequestedFor(urlEqualTo(POINTS + "?wait=true")).withRequestBody(equalToJson("""
                {"points": [{"id": "%s", "vector": {}, "payload": {"kind": "sync-state"}}]}""".formatted(STATE_POINT_ID))));
        assertThat(messages).containsExactly("Created vectorless metadata collection rag_metadata.");
    }

    @Test
    void write_shouldOnlyEnsureTheIndexes_whenTheCollectionExists() {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));

        records().write("state-1", Map.of("kind", "sync-state"));

        qdrant.verify(0, putRequestedFor(urlEqualTo(COLLECTION_PATH)));
        qdrant.verify(2, putRequestedFor(urlPathEqualTo(COLLECTION_PATH + "/index")));
    }

    @Test
    void ensureCollection_shouldHappenOnlyOnceInOneRun_andAgainInTheNextRun_whenTheCollectionWasDeletedBetween() {
        var firstRun = records();
        firstRun.write("state-1", Map.of("kind", "sync-state"));
        firstRun.read("state-1");
        firstRun.list(Map.of("kind", "sync-state"));
        qdrant.verify(1, putRequestedFor(urlEqualTo(COLLECTION_PATH)));

        records().write("state-1", Map.of("kind", "sync-state"));

        qdrant.verify(2, getRequestedFor(urlEqualTo("/collections")));
        qdrant.verify(2, putRequestedFor(urlEqualTo(COLLECTION_PATH)));
    }

    @Test
    void read_shouldCreateTheMissingCollectionBeforeReading_andFindNoRecord_whenItDoesNotExist() {
        assertThat(records().read("state-1")).isEmpty();

        qdrant.verify(putRequestedFor(urlEqualTo(COLLECTION_PATH)).withRequestBody(equalToJson("{\"vectors\": {}}")));
        qdrant.verify(postRequestedFor(urlEqualTo(POINTS)).withRequestBody(matchingJsonPath("$.ids[0]", equalTo(STATE_POINT_ID))));
    }

    @Test
    void read_shouldReturnThePayloadOfTheRecord() throws Exception {
        qdrant.stubFor(post(POINTS).willReturn(okJson("""
                {"result": [{"id": "%s", "payload": {"kind": "sync-state", "cursor": "2026-11-15"}}]}""".formatted(STATE_POINT_ID))));

        assertThat(records().read("state-1")).contains(JSON.readTree("{\"kind\": \"sync-state\", \"cursor\": \"2026-11-15\"}"));
    }

    @Test
    void readIfExists_shouldNeverCreateTheCollection_norReadFromAMissingOne() {
        assertThat(records().readIfExists("state-1")).isEmpty();

        qdrant.verify(0, putRequestedFor(urlEqualTo(COLLECTION_PATH)));
        qdrant.verify(0, postRequestedFor(urlEqualTo(POINTS)));
    }

    @Test
    void readIfExists_shouldReadTheRecord_whenTheCollectionExists() throws Exception {
        qdrant.stubFor(get("/collections").willReturn(okJson(COLLECTION_LISTED)));
        qdrant.stubFor(post(POINTS).willReturn(okJson("""
                {"result": [{"id": "%s", "payload": {"kind": "legacy"}}]}""".formatted(STATE_POINT_ID))));

        assertThat(records().readIfExists("state-1")).contains(JSON.readTree("{\"kind\": \"legacy\"}"));
        qdrant.verify(0, putRequestedFor(urlPathEqualTo(COLLECTION_PATH + "/index")));
    }

    @Test
    void list_shouldScrollTheRecordsWhoseFieldsHoldExactlyTheValues_andSkipThoseWithoutPayload() throws Exception {
        qdrant.stubFor(post(POINTS + "/scroll").willReturn(okJson("""
                {"result": {"points": [{"id": "a", "payload": {"kind": "fingerprint", "scope": "confluence:DEV"}},
                                       {"id": "b", "payload": {}}, {"id": "c"}], "next_page_offset": null}}""")));
        var fields = new LinkedHashMap<String, String>();
        fields.put("kind", "fingerprint");
        fields.put("scope", "confluence:DEV");

        var payloads = records().list(fields);

        assertThat(payloads).containsExactly(JSON.readTree("{\"kind\": \"fingerprint\", \"scope\": \"confluence:DEV\"}"));
        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/scroll")).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "kind", "match": {"value": "fingerprint"}},
                                     {"key": "scope", "match": {"value": "confluence:DEV"}}]},
                 "limit": 1000, "with_payload": true, "with_vector": false}""")));
    }

    @Test
    void delete_shouldDeleteTheRecordByItsPointId_withoutEnsuringTheCollection() {
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/delete")).willReturn(ok()));

        records().delete("state-1");

        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/delete?wait=true"))
                .withRequestBody(equalToJson("{\"points\": [\"%s\"]}".formatted(STATE_POINT_ID))));
        qdrant.verify(0, getRequestedFor(urlEqualTo("/collections")));
    }

    @Test
    void deleteByFilter_shouldDeleteTheRecordsTheFilterMatches_withoutEnsuringTheCollection() {
        qdrant.stubFor(post(urlPathEqualTo(POINTS + "/delete")).willReturn(ok()));
        var filter = new VectorFilter(List.of(new FieldCondition("kind", new MatchValue("log")),
                RangeCondition.before("storedAt", Instant.parse("2026-11-15T09:00:00Z"))), List.of());

        records().delete(filter);

        qdrant.verify(postRequestedFor(urlEqualTo(POINTS + "/delete?wait=true")).withRequestBody(equalToJson("""
                {"filter": {"must": [{"key": "kind", "match": {"value": "log"}},
                                     {"key": "storedAt", "range": {"lt": "2026-11-15T09:00:00+00:00"}}]}}""")));
        qdrant.verify(0, getRequestedFor(urlEqualTo("/collections")));
    }

    @Test
    void ofCollection_shouldKeepTheRecordsInTheNamedCollection_withoutTheIndexesOfTheMetadataCollection() {
        qdrant.stubFor(put("/collections/dashboard_state").willReturn(okJson("{\"result\": true}")));
        qdrant.stubFor(put(urlPathEqualTo("/collections/dashboard_state/points")).willReturn(ok()));

        var payload = new LinkedHashMap<String, Object>();
        payload.put("kind", "task");
        payload.put("endTime", null);

        MetadataRecords.ofCollection(config, "dashboard_state").write("task-t1", payload);

        qdrant.verify(putRequestedFor(urlEqualTo("/collections/dashboard_state")).withRequestBody(equalToJson("{\"vectors\": {}}")));
        qdrant.verify(0, putRequestedFor(urlPathEqualTo("/collections/dashboard_state/index")));
        qdrant.verify(putRequestedFor(urlEqualTo("/collections/dashboard_state/points?wait=true")).withRequestBody(equalToJson("""
                {"points": [{"id": "%s", "vector": {}, "payload": {"kind": "task", "endTime": null}}]}"""
                .formatted(QdrantRestClient.metadataPointId("task-t1")))));
    }

    private MetadataRecords records() {
        var client = new QdrantRestClient(config.qdrant(), NO_RETRIES);
        return new MetadataRecords(client, "rag_metadata", new PayloadIndexes(client, config.qdrant()));
    }
}
