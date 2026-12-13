// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.delegation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.quaia.core.utils.JsonMappers.fromData;
import static org.quaia.core.utils.JsonMappers.toData;

class DelegationRequestTest {
    private static final String CAPABILITY = "Summarizes the release notes";
    private static final Map<String, Object> PAYLOAD = Map.of("name", "Order a lamp", "steps", List.of());

    @Test
    void fromData_shouldReadTheCapabilityThePayloadAndTheTimeout() {
        var request = read(Map.of("timeoutSeconds", 12.5));

        assertThat(request).isEqualTo(new DelegationRequest(CAPABILITY, PAYLOAD, 12.5, null));
    }

    @Test
    void toData_shouldWriteTheThreeCamelCaseFields() {
        assertThat(toData(new DelegationRequest(CAPABILITY, PAYLOAD, 30, null)))
                .isEqualTo(Map.of("capability", CAPABILITY, "payload", PAYLOAD, "timeoutSeconds", 30.0));
    }

    static Stream<Arguments> invalidFields() {
        return Stream.of(
                arguments(Map.of("capability", ""), "capability: must have 1 to 1000 characters, but has 0"),
                arguments(Map.of("capability", "c".repeat(1001)), "capability: must have 1 to 1000 characters, but has 1001"),
                arguments(Map.of("taskName", ""), "taskName: must have 1 to 120 characters, but has 0"),
                arguments(Map.of("taskName", "t".repeat(121)), "taskName: must have 1 to 120 characters, but has 121"),
                arguments(Map.of("taskName", "Select\nprocedures"), "taskName: must have no control characters"),
                arguments(Map.of("timeoutSeconds", 0), "timeoutSeconds: must be greater than 0"),
                arguments(Map.of("timeoutSeconds", -1.5), "timeoutSeconds: must be greater than 0"),
                arguments(Map.of("payload", Map.of("blob", "x".repeat(999_990))),
                        "payload: has 1000001 bytes, more than the 1000000 allowed"),
                arguments(Map.of("payload", Map.of("blob", "😀%s".formatted("x".repeat(999_986)))),
                        "payload: has 1000001 bytes, more than the 1000000 allowed"));
    }

    @ParameterizedTest
    @MethodSource("invalidFields")
    void fromData_shouldRefuseAnInvalidField_withItsReason(Map<String, Object> overrides, String reason) {
        assertThatThrownBy(() -> read(overrides)).isInstanceOf(IllegalArgumentException.class).hasMessage(reason);
    }

    @ParameterizedTest
    @CsvSource({"capability, capability: is required", "payload, payload: is required",
            "timeoutSeconds, timeoutSeconds: must be greater than 0"})
    void fromData_shouldRefuseAMissingField(String field, String reason) {
        var fields = fieldsWith(Map.of());
        fields.remove(field);

        assertThatThrownBy(() -> fromData(fields, DelegationRequest.class)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage(reason);
    }

    @Test
    void fromData_shouldRefuseAFieldTheRequestDoesNotHave_andAPayloadThatIsNoObject() {
        assertThatThrownBy(() -> read(Map.of("command", "drop"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("command");
        assertThatThrownBy(() -> read(Map.of("payload", List.of("x")))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("LinkedHashMap");
    }

    @Test
    void fromData_shouldAcceptTheLongestCapability_andTheLargestPayloadCountedInUtf8Bytes() {
        var blob = "😀%s".formatted("x".repeat(999_985));

        var request = read(Map.of("capability", "😀".repeat(1000), "payload", Map.of("blob", blob)));

        assertThat(request.capability().codePointCount(0, request.capability().length())).isEqualTo(1000);
        assertThat(request.payload()).containsEntry("blob", blob);
    }

    @Test
    void displayName_shouldBeTheTaskName_orTheCapabilityWhenTheRequestHasNone() {
        assertThat(read(Map.of("taskName", "😀".repeat(120))).displayName()).isEqualTo("😀".repeat(120));
        assertThat(read(Map.of()).displayName()).isEqualTo(CAPABILITY);
    }

    @Test
    void payload_shouldKeepTheNullsOfTheJsonObject() {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("comment", null);

        assertThat(read(Map.of("payload", payload)).payload()).containsEntry("comment", null);
    }

    @ParameterizedTest
    @CsvSource({"12.5, PT12.5S", "1800, PT30M", "5000, PT30M"})
    void timeout_shouldBeTheRequestedTime_atMostTheCap(double timeoutSeconds, Duration expected) {
        assertThat(new DelegationRequest(CAPABILITY, PAYLOAD, timeoutSeconds, null).timeout(Duration.ofMinutes(30))).isEqualTo(expected);
    }

    private static DelegationRequest read(Map<String, Object> overrides) {
        return fromData(fieldsWith(overrides), DelegationRequest.class);
    }

    private static Map<String, Object> fieldsWith(Map<String, Object> overrides) {
        var fields = new HashMap<String, Object>(Map.of("capability", CAPABILITY, "payload", PAYLOAD, "timeoutSeconds", 900));
        fields.putAll(overrides);
        return fields;
    }
}
