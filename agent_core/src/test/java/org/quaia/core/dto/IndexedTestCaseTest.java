// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.clients.testmanagement.TestManagementClientTest.LOGIN;

class IndexedTestCaseTest {
    // The payloads are written by the plain mapper of HttpCalls, which sends every upsert body.
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant INDEXED_AT = Instant.parse("2026-11-16T08:05:03.120Z");

    @Test
    void of_shouldIndexThePlainTextWithItsSha256AndTheIndexTime() {
        var indexed = IndexedTestCase.of("PROJ", LOGIN, INDEXED_AT);

        assertThat(indexed).isEqualTo(new IndexedTestCase("test_case", "PROJ", "PROJ-T1", LOGIN.plainText(),
                "76ea8823b2dcf06d99ba9b0a08e606bf6c62076a8e1599affcbc92c21649bd96", "2026-11-16T08:05:03.120000+00:00"));
    }

    @Test
    void pointId_shouldBeTheNameBasedUuidOfTheKeyOnly_whateverTheProjectOrTheContent() {
        var expected = PointId.of(UUID.fromString("3d6904cb-b031-5d67-aa7c-a9565f8f75ab"));
        var renamed = new StoredTestCase("PROJ-T1", List.of(), "Logout", "", "", null, List.of(), null, List.of());

        assertThat(IndexedTestCase.of("PROJ", LOGIN, INDEXED_AT).pointId()).isEqualTo(expected);
        assertThat(IndexedTestCase.of("OTHER", renamed, Instant.EPOCH).pointId()).isEqualTo(expected);
    }

    @Test
    void of_shouldStoreATestCaseWithoutAKeyUnderTheEmptyKey() {
        var keyless = new StoredTestCase(null, List.of(), "N", "O", "", null, List.of(), null, List.of());

        var indexed = IndexedTestCase.of("PROJ", keyless, INDEXED_AT);

        assertThat(indexed.testCaseKey()).isEmpty();
        assertThat(indexed.pointId()).isEqualTo(PointId.of(UUID.fromString("02f043e3-b916-5b6a-9ff9-d7f01034950d")));
    }

    @Test
    void payload_shouldHoldOnlyTheIndexFields_inCamelCase() throws JsonProcessingException {
        var payload = MAPPER.readTree(MAPPER.writeValueAsString(IndexedTestCase.of("PROJ", LOGIN, INDEXED_AT)));

        assertThat(payload.properties()).extracting(field -> field.getKey())
                .containsExactly("source", "projectKey", "testCaseKey", "text", "contentHash", "indexedAt");
        assertThat(payload.get("source").asText()).isEqualTo("test_case");
        assertThat(payload.get("projectKey").asText()).isEqualTo("PROJ");
        assertThat(payload.get("testCaseKey").asText()).isEqualTo("PROJ-T1");
    }

    @Test
    void toIndexedRecord_shouldIndexThePlainTextUnderThePointIdWithTheRecordAsPayload() {
        var indexed = IndexedTestCase.of("PROJ", LOGIN, INDEXED_AT);

        assertThat(indexed.toIndexedRecord()).isEqualTo(new IndexedRecord(indexed.pointId(), LOGIN.plainText(), indexed));
    }

    @Test
    void projectFilter_shouldMatchTheStoredTestCasesOfTheProject() {
        assertThat(IndexedTestCase.projectFilter("PROJ")).isEqualTo(new VectorFilter(List.of(
                new FieldCondition("source", new MatchValue("test_case")), new FieldCondition("projectKey", new MatchValue("PROJ"))),
                List.of()));
    }
}
