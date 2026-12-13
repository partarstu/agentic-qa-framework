// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.vector.MetadataRecords;

import java.util.Map;
import java.util.Optional;

/** The cursor of each scope, which records the last run that finished without failures, in the metadata collection. */
public final class SyncStateStore {
    private static final String STATE_KIND = "sync-state";

    private final ScopedRecords states;

    public SyncStateStore(@NotNull MetadataRecords records) {
        this.states = new ScopedRecords(records, STATE_KIND);
    }

    /** The scope's cursor read into the given record, if one is stored. */
    public <T> @NotNull Optional<T> cursor(@NotNull SyncScope scope, @NotNull Class<T> type) {
        return states.read(states.recordId(scope), type);
    }

    /** Stores the cursor's fields as the scope's cursor, replacing the previous one. */
    public void save(@NotNull SyncScope scope, @NotNull Object cursor) {
        states.write(states.recordId(scope), scope, Map.of(), cursor);
    }

    /** Deletes the scope's cursor, so that its next run starts from the beginning. */
    public void reset(@NotNull SyncScope scope) {
        states.delete(states.recordId(scope));
    }
}
