// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.stream.StreamSupport;

import static java.util.Objects.requireNonNullElse;

/**
 * Reads a test case listing as a test management system answers it: a missing field reads as empty, while a field that is present with
 * another JSON type than expected, {@code null} included, fails the listing, so that a malformed answer is never taken for an empty one.
 */
final class TestCaseJson {

    private TestCaseJson() {
    }

    /**
     * The answer itself as a JSON object.
     *
     * @throws IllegalStateException if it is none
     */
    static JsonNode requiredObject(JsonNode answer, String what, String system) {
        if (!answer.isObject()) {
            throw new IllegalStateException("%s answered the %s of a listing with no JSON object".formatted(system, what));
        }
        return answer;
    }

    /**
     * The object of the field, or a missing node when the field is missing.
     *
     * @throws IllegalStateException if the field holds no object
     */
    static JsonNode objectOrMissing(JsonNode node, String field, String system) {
        var value = node.path(field);
        if (!value.isMissingNode() && !value.isObject()) {
            throw malformed(system, field, "object");
        }
        return value;
    }

    /**
     * The elements of the array field, none when the field is missing.
     *
     * @throws IllegalStateException if the field holds no array
     */
    static List<JsonNode> arrayOrEmpty(JsonNode node, String field, String system) {
        var value = node.path(field);
        if (value.isMissingNode()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw malformed(system, field, "array");
        }
        return StreamSupport.stream(value.spliterator(), false).toList();
    }

    /**
     * The text of a field the test case cannot do without.
     *
     * @throws IllegalStateException if the field is missing or holds no text
     */
    static String requiredText(JsonNode node, String field, String system) {
        var text = node.path(field).textValue();
        if (text == null) {
            throw new IllegalStateException("%s listed a test case without the text of its '%s'".formatted(system, field));
        }
        return text;
    }

    /** The text of the field, or an empty one when it is missing or holds no text. */
    static String textOrEmpty(JsonNode node, String field) {
        return requireNonNullElse(node.path(field).textValue(), "");
    }

    /**
     * The values of the array field as texts, none when it is missing.
     *
     * @throws IllegalStateException if the field holds no array
     */
    static List<String> texts(JsonNode node, String field, String system) {
        return arrayOrEmpty(node, field, system).stream().map(JsonNode::asText).toList();
    }

    private static IllegalStateException malformed(String system, String field, String type) {
        return new IllegalStateException("%s answered a listing whose '%s' is no JSON %s".formatted(system, field, type));
    }
}
