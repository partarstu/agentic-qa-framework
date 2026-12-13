// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

class JsonMappersTest {

    record Timed(Instant startedAt) {
    }

    record UiElementView(String name, String ownDescription, String anchorsDescription, String parentSummary) {
    }

    record Counts(long count, Long total, int small, Integer other) {
    }

    record RequestBody(String labelText, Long pageId, boolean isFlag) {
    }

    record ValidatedBody(String labelText) {
        ValidatedBody {
            if (labelText.isBlank()) {
                throw new IllegalArgumentException("labelText must not be blank");
            }
        }
    }

    record PatternBody(String namePattern) {
        PatternBody {
            try {
                Pattern.compile(namePattern);
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException("Invalid name pattern '%s'".formatted(namePattern), e);
            }
        }
    }

    @Test
    void toJson_shouldWriteAnInstantInUtcWithItsOffset() {
        assertThat(JsonMappers.toJson(new Timed(Instant.parse("2026-11-16T08:05:03.120Z"))))
                .isEqualTo("{\"startedAt\":\"2026-11-16T08:05:03.120000+00:00\"}");
    }

    @Test
    void fromJson_shouldReadAnInstantWithAnyOffset() {
        assertThat(JsonMappers.fromJson("{\"startedAt\":\"2026-11-16T10:05:03+02:00\"}", Timed.class))
                .isEqualTo(new Timed(Instant.parse("2026-11-16T08:05:03Z")));
    }

    @Test
    void fromJson_shouldRefuseAnInstantWithoutItsOffsetOrOfAnotherType() {
        assertThatThrownBy(() -> JsonMappers.fromJson("{\"startedAt\":\"2026-11-16T08:05:03\"}", Timed.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("an ISO-8601 time with its offset is expected");
        assertThatThrownBy(() -> JsonMappers.fromJson("{\"startedAt\":[1]}", Timed.class)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toJson_shouldWriteTheErrorArtifactUnderItsCamelCaseName() {
        assertThat(JsonMappers.toJson(new AgentExecutionError("The model is unavailable")))
                .isEqualTo("{\"errorMessage\":\"The model is unavailable\"}");
    }

    @Test
    void toJson_shouldWriteNullFields() {
        record Sample(String someValue, Integer otherValue) {
        }

        assertThat(JsonMappers.toJson(new Sample(null, null))).isEqualTo("{\"someValue\":null,\"otherValue\":null}");
    }

    @Test
    void toJson_shouldWriteABooleanPredicateComponentUnderItsComponentName() {
        assertThat(JsonMappers.toJson(new RequestBody("PROJ", 42L, true)))
                .isEqualTo("{\"labelText\":\"PROJ\",\"pageId\":42,\"isFlag\":true}");
    }

    @Test
    void fromJson_shouldIgnoreUnknownFields() {
        assertThat(JsonMappers.fromJson("{\"errorMessage\":\"failed\",\"extra\":1}", AgentExecutionError.class))
                .isEqualTo(new AgentExecutionError("failed"));
    }

    @Test
    void fromJson_shouldIgnoreASnakeCaseName() {
        assertThat(JsonMappers.fromJson("{\"error_message\":\"failed\",\"errorMessage\":\"kept\"}", AgentExecutionError.class))
                .isEqualTo(new AgentExecutionError("kept"));
    }

    @Test
    void fromJson_shouldFailWithIllegalArgument_whenTheJsonIsMalformed() {
        assertThatThrownBy(() -> JsonMappers.fromJson("{\"errorMessage\":", AgentExecutionError.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Invalid AgentExecutionError JSON");
    }

    @Test
    void fromJson_shouldFailWithIllegalArgument_whenTheJsonIsNull() {
        assertThatThrownBy(() -> JsonMappers.fromJson("null", AgentExecutionError.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid AgentExecutionError JSON: the value is null");
        assertThatThrownBy(() -> JsonMappers.fromJson(" null ", new TypeReference<List<AgentExecutionError>>() {
        })).isInstanceOf(IllegalArgumentException.class).hasMessageEndingWith("JSON: the value is null");
    }

    @Test
    void fromJson_shouldFailWithIllegalArgument_whenTheJsonOfAGenericTypeIsMalformed() {
        assertThatThrownBy(() -> JsonMappers.fromJson("[{", new TypeReference<List<AgentExecutionError>>() {
        })).isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("Invalid java.util.List<");
    }

    @Test
    void fromJson_shouldReadAGenericType() {
        var errors = JsonMappers.fromJson("[{\"errorMessage\":\"first\"}]", new TypeReference<List<AgentExecutionError>>() {
        });

        assertThat(errors).containsExactly(new AgentExecutionError("first"));
    }

    @Test
    void fromJson_shouldReadTheJsonNullAsANullNode_whenTheTargetIsAJsonNode() {
        assertThat(JsonMappers.fromJson("null", JsonNode.class)).isEqualTo(NullNode.getInstance());
    }

    @Test
    void fromJson_shouldReadAWholeNumberWrittenAsAFloat_asAnInteger() {
        assertThat(JsonMappers.fromJson("{\"count\":3.0,\"total\":4.0,\"small\":5.0,\"other\":6.00}", Counts.class))
                .isEqualTo(new Counts(3L, 4L, 5, 6));
    }

    @Test
    void fromJson_shouldReadIntegersAndNullsAsBefore() {
        assertThat(JsonMappers.fromJson("{\"count\":3,\"total\":null,\"small\":5,\"other\":null}", Counts.class))
                .isEqualTo(new Counts(3L, null, 5, null));
        assertThat(JsonMappers.fromJson("{\"count\":null,\"small\":\"7\"}", Counts.class)).isEqualTo(new Counts(0L, null, 7, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"count\":3.5}", "{\"total\":0.1}", "{\"small\":2.25}", "{\"other\":-1.5}", "{\"small\":3.0e10}"})
    void fromJson_shouldRejectAFractionalOrOversizedNumberForAnInteger(String json) {
        assertThatThrownBy(() -> JsonMappers.fromJson(json, Counts.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("a whole number is expected");
    }

    @Test
    void fromData_shouldReadAWholeNumberOfACallersDataAsAnInteger() {
        assertThat(JsonMappers.fromData(Map.of("count", 3.0, "small", 2.0), Counts.class)).isEqualTo(new Counts(3L, null, 2, null));
    }

    @Test
    void fromData_shouldRejectAnUnknownField_namingIt() {
        assertThatThrownBy(() -> JsonMappers.fromData(Map.of("count", 3.0, "extra", 1), Counts.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Unrecognized field \"extra\"");
    }

    @Test
    void fromData_shouldRejectASnakeCaseName_asAnUnknownField() {
        assertThatThrownBy(() -> JsonMappers.fromData(Map.of("label_text", "PROJ"), RequestBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Unrecognized field \"label_text\"");
    }

    @Test
    void fromData_shouldGiveTheRecordsOwnReason_whenItsConstructorRefusesAComponent() {
        assertThatThrownBy(() -> JsonMappers.fromData(Map.of("labelText", " "), ValidatedBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("labelText must not be blank");
    }

    @Test
    void fromData_shouldGiveTheRecordsOwnReason_whenThatReasonHasACauseOfItsOwn() {
        assertThatThrownBy(() -> JsonMappers.fromData(Map.of("namePattern", "([unclosed"), PatternBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid name pattern '([unclosed'");
    }

    @Test
    void toData_shouldReturnTheCamelCaseObjectStructureWithoutNullValues() {
        var data = JsonMappers.toData(new UiElementView("Sign in", null, "Below the form", "Login form"));

        assertThat(data).containsExactly(entry("name", "Sign in"), entry("anchorsDescription", "Below the form"),
                entry("parentSummary", "Login form"));
    }

    @Test
    void toFields_shouldReturnTheCamelCaseObjectStructureWithItsNullValues() {
        var fields = JsonMappers.toFields(new UiElementView("Sign in", null, "Below the form", "Login form"));

        assertThat(fields).containsExactly(entry("name", "Sign in"), entry("ownDescription", null),
                entry("anchorsDescription", "Below the form"), entry("parentSummary", "Login form"));
    }

    @Test
    void toJsonWithoutNulls_shouldWriteCamelCaseFieldsWithoutNullValues() {
        var json = JsonMappers.toJsonWithoutNulls(new UiElementView("Sign in", null, "Below the form", "Login form"));

        assertThat(json).isEqualTo("{\"name\":\"Sign in\",\"anchorsDescription\":\"Below the form\",\"parentSummary\":\"Login form\"}");
    }

    @Test
    void toJsonWithoutNulls_shouldReportTheType_whenTheValueCannotBeSerialized() {
        assertThatThrownBy(() -> JsonMappers.toJsonWithoutNulls(new Object()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Could not serialize Object to JSON");
    }

    @Test
    void fromRequestBody_shouldReadACamelCaseBody_ignoringUnknownFields_andTurningTextIntoANumberWhereOneIsExpected() {
        var body = "{\"labelText\": \"PROJ\", \"pageId\": \"42\", \"isFlag\": true, \"unknown\": 1}";

        assertThat(JsonMappers.fromRequestBody(body, RequestBody.class)).isEqualTo(new RequestBody("PROJ", 42L, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"labelText\": 123}", "{\"labelText\": 1.5}", "{\"labelText\": false}"})
    void fromRequestBody_shouldRefuseANumberOrABoolean_whereTheRecordExpectsText(String body) {
        assertThatThrownBy(() -> JsonMappers.fromRequestBody(body, RequestBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Cannot coerce ");
    }

    @Test
    void fromRequestBody_shouldRefuseTheJsonNull_asNoObject() {
        assertThatThrownBy(() -> JsonMappers.fromRequestBody("null", RequestBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The body must be a JSON object");
    }

    @Test
    void fromRequestBody_shouldGiveTheRecordsOwnReason_whenItsConstructorRefusesAComponent() {
        assertThatThrownBy(() -> JsonMappers.fromRequestBody("{\"labelText\": \" \"}", ValidatedBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("labelText must not be blank");
    }

    @Test
    void fromRequestBody_shouldGiveTheRecordsOwnReason_whenThatReasonHasACauseOfItsOwn() {
        assertThatThrownBy(() -> JsonMappers.fromRequestBody("{\"namePattern\": \"([unclosed\"}", PatternBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid name pattern '([unclosed'");
    }

    @Test
    void fromRequestBody_shouldGiveTheParsersReason_whenTheBodyIsNoJson() {
        assertThatThrownBy(() -> JsonMappers.fromRequestBody("{not json", RequestBody.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Unexpected character ");
    }

    @Test
    void fromJson_shouldStillTurnANumberIntoText() {
        assertThat(JsonMappers.fromJson("{\"labelText\": 123}", RequestBody.class)).isEqualTo(new RequestBody("123", null, false));
    }

    @Test
    void plainAndWithTime_shouldKeepJacksonsDefaults() throws Exception {
        assertThat(JsonMappers.PLAIN.writeValueAsString(Map.of("snake_name", 1))).isEqualTo("{\"snake_name\":1}");
        assertThat(JsonMappers.WITH_TIME.writeValueAsString(new Timed(Instant.parse("2026-11-16T08:05:03Z"))))
                .isEqualTo("{\"startedAt\":\"2026-11-16T08:05:03Z\"}");
    }
}
