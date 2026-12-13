// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.model.node;

import java.util.UUID;

import static java.util.Objects.requireNonNull;

/**
 * Represents a TestCase node in the knowledge graph, tracking which test cases use which procedures.
 */
public record TestCase(UUID id, String name) implements IEntity {

    public static final String LABEL = "TestCase";
    public static final String PROP_NAME = "name";

    public TestCase {
        requireNonNull(id, "id");
        requireNonNull(name, "name");
    }

    public static TestCase create(String name) {
        return new TestCase(UUID.randomUUID(), name);
    }
}
