// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.schema;

/**
 * Represents a single versioned schema migration step for Neo4j.
 *
 * @param version         the sequential migration version number
 * @param description     a human-readable description of what this migration does
 * @param cypherStatement the Cypher statement to execute for this migration
 */
public record Migration(int version, String description, String cypherStatement) {
}
