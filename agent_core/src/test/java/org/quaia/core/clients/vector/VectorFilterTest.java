// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.HasId;
import org.quaia.core.clients.vector.VectorFilter.MatchAny;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorFilter.RangeCondition;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class VectorFilterTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void json_shouldWriteAnIdConditionNextToTheFieldConditionsOfMust() throws JsonProcessingException {
        var pageId = UUID.fromString("5d417914-f4cd-59ab-9252-13cc306b3751");
        var filter = new VectorFilter(List.of(new HasId(List.of(PointId.of(pageId), PointId.of(3))),
                new FieldCondition("spaceKey", new MatchValue("DEV"))), List.of());

        assertThat(JSON.readTree(JSON.writeValueAsString(filter))).isEqualTo(JSON.readTree("""
                {"must": [{"has_id": ["5d417914-f4cd-59ab-9252-13cc306b3751", 3]}, {"key": "spaceKey", "match": {"value": "DEV"}}]}"""));
    }

    @Test
    void json_shouldWriteTheFieldConditionsAsBefore_andLeaveOutAnEmptyList() throws JsonProcessingException {
        var filter = new VectorFilter(List.of(new FieldCondition("projectKey", new MatchValue("KAN"))),
                List.of(new FieldCondition("status", new MatchAny(List.of("Done", "Closed")))));

        assertThat(JSON.readTree(JSON.writeValueAsString(filter))).isEqualTo(JSON.readTree("""
                {"must": [{"key": "projectKey", "match": {"value": "KAN"}}],
                 "must_not": [{"key": "status", "match": {"any": ["Done", "Closed"]}}]}"""));
        assertThat(JSON.writeValueAsString(new VectorFilter(List.of(), List.of()))).isEqualTo("{}");
    }

    @Test
    void json_shouldWriteADatetimeRangeCondition_withTheTimeBeforeWhichTheFieldHolds() throws JsonProcessingException {
        var filter = new VectorFilter(List.of(new FieldCondition("kind", new MatchValue("log")),
                RangeCondition.before("storedAt", Instant.parse("2026-11-15T09:00:00.123456Z"))), List.of());

        assertThat(JSON.readTree(JSON.writeValueAsString(filter))).isEqualTo(JSON.readTree("""
                {"must": [{"key": "kind", "match": {"value": "log"}},
                          {"key": "storedAt", "range": {"lt": "2026-11-15T09:00:00.123456+00:00"}}]}"""));
    }
}
