// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.vector.MetadataRecords;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.quaia.core.clients.vector.sync.ScopedRecords.KIND;
import static org.quaia.core.clients.vector.sync.ScopedRecords.SCOPE;
import static org.quaia.core.utils.JsonMappers.fromJson;

/**
 * The fingerprint of each synced item (a page body, an attachment, a file), by which a run recognises unchanged content, stored in the
 * metadata collection without calling the embedding service.
 */
public final class FingerprintStore {
    private static final String FINGERPRINT_KIND = "sync-fingerprint";
    private static final String ITEM_KEY = "itemKey";

    private final ScopedRecords fingerprints;

    public FingerprintStore(@NotNull MetadataRecords records) {
        this.fingerprints = new ScopedRecords(records, FINGERPRINT_KIND);
    }

    /**
     * Every fingerprint of the scope, read into the given record, by item key ({@code page:<id>}, {@code attachment:<id>}), read in one
     * listing; a listed record of another kind or scope, or one without an item key, is left out.
     */
    public <T> @NotNull Map<String, T> loadScope(@NotNull SyncScope scope, @NotNull Class<T> type) {
        var byItemKey = new LinkedHashMap<String, T>();
        for (var payload : fingerprints.list(scope)) {
            if (belongsTo(payload, scope)) {
                byItemKey.put(payload.path(ITEM_KEY).asText(), fromJson(payload.toString(), type));
            }
        }
        return Collections.unmodifiableMap(byItemKey);
    }

    private boolean belongsTo(JsonNode payload, SyncScope scope) {
        return payload.path(KIND).asText().equals(fingerprints.kind())
                && payload.path(SCOPE).asText().equals(scope.key())
                && !payload.path(ITEM_KEY).asText().isEmpty();
    }

    /** Stores the item's fingerprint, replacing the previous one. */
    public void save(@NotNull SyncScope scope, @NotNull String itemKey, @NotNull Object fingerprint) {
        fingerprints.write(fingerprints.recordId(scope, itemKey), scope, Map.of(ITEM_KEY, itemKey), fingerprint);
    }

    public void delete(@NotNull SyncScope scope, @NotNull String itemKey) {
        fingerprints.delete(fingerprints.recordId(scope, itemKey));
    }
}
