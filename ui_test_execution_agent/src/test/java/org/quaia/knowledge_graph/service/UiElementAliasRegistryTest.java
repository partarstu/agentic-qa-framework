// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class UiElementAliasRegistryTest {

    private final UiElementAliasRegistry registry = new UiElementAliasRegistry();

    @Test
    void shouldKeepTheSameAliasForTheSameElement() {
        var elementId = UUID.randomUUID();

        var alias = registry.aliasFor(elementId);

        assertThat(alias).isEqualTo(registry.aliasFor(elementId));
    }

    @Test
    void shouldGiveDistinctAliasesToDistinctElements() {
        var firstAlias = registry.aliasFor(UUID.randomUUID());
        var secondAlias = registry.aliasFor(UUID.randomUUID());

        assertThat(firstAlias).isNotEqualTo(secondAlias);
    }

    @Test
    void shouldResolveAnAliasBackToItsElement() {
        var elementId = UUID.randomUUID();

        var alias = registry.aliasFor(elementId);

        assertThat(registry.resolve(alias)).contains(elementId);
    }

    @Test
    void shouldResolveAnAliasIgnoringSurroundingWhitespace() {
        var elementId = UUID.randomUUID();

        var alias = registry.aliasFor(elementId);

        assertThat(registry.resolve("  %s ".formatted(alias))).contains(elementId);
    }

    /** IDs also reach the model inside knowledge tool results, and those are not aliased. */
    @Test
    void shouldResolveAPlainUuidThatWasNeverAliased() {
        var elementId = UUID.randomUUID();

        assertThat(registry.resolve(elementId.toString())).contains(elementId);
    }

    @Test
    void shouldNotResolveSomethingWhichIsNeitherAnAliasNorAUuid() {
        assertThat(registry.resolve("no-such-element")).isEmpty();
    }

    @Test
    void shouldTreatABlankIdAsAbsent() {
        assertThat(registry.aliasFor((String) null)).isNull();
        assertThat(registry.aliasFor("   ")).isNull();
    }

    @Test
    void shouldAliasAnIdHeldAsString() {
        var elementId = UUID.randomUUID();

        var alias = registry.aliasFor(elementId.toString());

        assertThat(alias).isEqualTo(registry.aliasFor(elementId));
    }
}
