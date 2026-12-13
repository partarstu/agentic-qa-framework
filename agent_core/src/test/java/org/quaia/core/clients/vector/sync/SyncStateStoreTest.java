// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SyncStateStoreTest {
    private static final SyncScope SCOPE = new SyncScope("jira", "PROJ");
    private static final String STATE_ID = "sync-state-jira:PROJ";

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final SyncStateStore store = new SyncStateStore(metadata.mock);

    record Cursor(String lastUpdate, int processedCount, @Nullable String note) {
    }

    @Test
    void save_shouldStoreTheCursorsFieldsAfterItsKindAndScope_andCursorShouldReadThemBack() {
        store.save(SCOPE, new Cursor("2026-01-01T00:00:00Z", 3, null));

        var stored = metadata.records.get(STATE_ID);
        assertThat(stored.properties()).extracting(Map.Entry::getKey)
                .containsExactly("kind", "scope", "lastUpdate", "processedCount", "note");
        assertThat(stored.path("kind").asText()).isEqualTo("sync-state");
        assertThat(stored.path("scope").asText()).isEqualTo("jira:PROJ");
        assertThat(stored.path("note").isNull()).isTrue();
        assertThat(store.cursor(SCOPE, Cursor.class)).contains(new Cursor("2026-01-01T00:00:00Z", 3, null));
    }

    @Test
    void save_shouldReplaceThePreviousCursor() {
        store.save(SCOPE, new Cursor("2026-01-01T00:00:00Z", 3, "first"));

        store.save(SCOPE, new Cursor("2026-01-02T00:00:00Z", 0, null));

        assertThat(store.cursor(SCOPE, Cursor.class)).contains(new Cursor("2026-01-02T00:00:00Z", 0, null));
    }

    @Test
    void reset_shouldDeleteTheCursor() {
        store.save(SCOPE, new Cursor("x", 1, null));

        store.reset(SCOPE);

        assertThat(store.cursor(SCOPE, Cursor.class)).isEmpty();
        assertThat(metadata.records).isEmpty();
    }

    @Test
    void cursor_shouldBeEmpty_whenTheScopeHasNone() {
        store.save(new SyncScope("jira", "OTHER"), new Cursor("x", 1, null));

        assertThat(store.cursor(new SyncScope("jira", "NOPE"), Cursor.class)).isEmpty();
    }
}
