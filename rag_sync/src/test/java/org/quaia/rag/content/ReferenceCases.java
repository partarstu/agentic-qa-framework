// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.content;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;

/** The reference Markdown and chunks of the stored chunk texts, generated once from the reference implementation into test resources. */
final class ReferenceCases {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ReferenceCases() {
    }

    static JsonNode read(String resource) {
        try (var input = ReferenceCases.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing test resource %s".formatted(resource));
            }
            return MAPPER.readTree(input);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
