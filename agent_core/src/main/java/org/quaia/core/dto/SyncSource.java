// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;

/** The sources a RAG sync reads, named by the value the sync job takes as its first argument and the local sync service as its path. */
public enum SyncSource {
    JIRA("jira"),
    TEST_CASES("test_cases"),
    SHAREPOINT("sharepoint"),
    CONFLUENCE("confluence");

    private final String value;

    SyncSource(@NotNull String value) {
        this.value = value;
    }

    public @NotNull String value() {
        return value;
    }
}
