// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.jetbrains.annotations.NotNull;

/**
 * What one sync covers, e.g. the Jira project {@code PROJ} or the Confluence space {@code DEV}; one sync runs per scope at a time.
 *
 * @param source  the kind of content synced, e.g. {@code jira}, {@code test_cases}, {@code confluence} or {@code sharepoint}
 * @param scopeId the project key, space key or drive id within the source
 */
public record SyncScope(@NotNull String source, @NotNull String scopeId) {

    /** The key that names the scope in every stored record, {@code <source>:<scope id>}. */
    public @NotNull String key() {
        return "%s:%s".formatted(source, scopeId);
    }

    @Override
    public @NotNull String toString() {
        return key();
    }
}
