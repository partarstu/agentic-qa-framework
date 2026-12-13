// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PointIdTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID ID = UUID.fromString("29bb2c05-8f4a-5367-bf92-e1b37d7d37c9");

    @Test
    void json_shouldWriteANumericIdAsANumberAndAUuidAsAString() throws JsonProcessingException {
        assertThat(JSON.writeValueAsString(List.of(PointId.of(10042), PointId.of(ID))))
                .isEqualTo("[10042,\"29bb2c05-8f4a-5367-bf92-e1b37d7d37c9\"]");
    }

    @Test
    void json_shouldReadTheIdsQdrantAnswersWith_theLargestUnsignedIntegerIncluded() throws JsonProcessingException {
        var ids = JSON.readValue("[7, \"29bb2c05-8f4a-5367-bf92-e1b37d7d37c9\", 18446744073709551615]",
                PointId[].class);

        assertThat(ids).containsExactly(PointId.of(7), PointId.of(ID), new PointId.Numeric(new BigInteger("18446744073709551615")));
    }

    @Test
    void toString_shouldBeTheBareValue_soThatLogLinesShowTheIds() {
        assertThat(List.of(PointId.of(5), PointId.of(ID))).hasToString("[5, 29bb2c05-8f4a-5367-bf92-e1b37d7d37c9]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "18446744073709551616"})
    void numeric_shouldRefuseAValueOutsideTheUnsigned64BitRange(String value) {
        assertThatThrownBy(() -> new PointId.Numeric(new BigInteger(value))).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A numeric point id must be an unsigned 64-bit integer, but is %s".formatted(value));
    }

    @ParameterizedTest
    @CsvSource({"quaia:document:confluence:att-1:1:0, 5d417914-f4cd-59ab-9252-13cc306b3751",
            "quaia:document:sharepoint:01ABC:4:0, 4545293f-399f-5373-9a22-6d2d2ce2ee9e",
            "quaia:test-case:PROJ-T1, 3d6904cb-b031-5d67-aa7c-a9565f8f75ab"})
    void nameBased_shouldBeTheUuidThatThePythonServicesDeriveForTheName(String name, String expectedId) {
        assertThat(PointId.nameBased(name)).isEqualTo(PointId.of(UUID.fromString(expectedId)));
    }

    @Test
    void json_shouldRefuseAValueThatIsNeitherANumberNorAUuid() {
        assertThatThrownBy(() -> JSON.readValue("[true]", PointId[].class)).hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JSON.readValue("[\"KAN-1\"]", PointId[].class)).hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
