// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.security.SecretRegistry;
import org.quaia.core.utils.JsonMappers;

/** Converts the values of the panel's routes to redacted JSON with {@link JsonMappers#WITH_TIME}, the panel's one mapper. */
final class PanelJson {
    private PanelJson() {
    }

    /** Converts the value to JSON with every string in it redacted, for content whose texts come from the graph or an LLM. */
    static @NotNull JsonNode redactedTree(@NotNull Object value) {
        return redact(JsonMappers.WITH_TIME.valueToTree(value));
    }

    private static JsonNode redact(JsonNode node) {
        switch (node) {
            case TextNode text -> {
                return TextNode.valueOf(SecretRegistry.global().redact(text.textValue()));
            }
            case ObjectNode object -> object.properties().forEach(field -> field.setValue(redact(field.getValue())));
            case ArrayNode array -> {
                for (int index = 0; index < array.size(); index++) {
                    array.set(index, redact(array.get(index)));
                }
            }
            default -> {
            }
        }
        return node;
    }
}
