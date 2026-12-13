// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.vector.MetadataRecords;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.core.utils.JsonMappers.toFields;

/**
 * The records of one kind in the metadata collection, each stored under {@code <kind>-<scope>[-<item key>]} with its kind and scope in
 * front of its own fields.
 */
final class ScopedRecords {
    static final String KIND = "kind";
    static final String SCOPE = "scope";

    private final MetadataRecords records;
    private final String kind;

    ScopedRecords(@NotNull MetadataRecords records, @NotNull String kind) {
        this.records = records;
        this.kind = kind;
    }

    @NotNull String recordId(@NotNull SyncScope scope) {
        return "%s-%s".formatted(kind, scope.key());
    }

    @NotNull String recordId(@NotNull SyncScope scope, @NotNull String itemKey) {
        return "%s-%s-%s".formatted(kind, scope.key(), itemKey);
    }

    /** Writes the record's fields after its kind, its scope and the given leading fields, replacing the record with the same id. */
    void write(@NotNull String recordId, @NotNull SyncScope scope, @NotNull Map<String, Object> leadingFields, @NotNull Object fields) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put(KIND, kind);
        payload.put(SCOPE, scope.key());
        payload.putAll(leadingFields);
        payload.putAll(toFields(fields));
        records.write(recordId, payload);
    }

    @NotNull Optional<JsonNode> read(@NotNull String recordId) {
        return records.read(recordId);
    }

    <T> @NotNull Optional<T> read(@NotNull String recordId, @NotNull Class<T> type) {
        return read(recordId).map(payload -> fromJson(payload.toString(), type));
    }

    /** The payloads of every record of this kind stored for the scope. */
    @NotNull List<JsonNode> list(@NotNull SyncScope scope) {
        return records.list(Map.of(KIND, kind, SCOPE, scope.key()));
    }

    /** The payloads of every record of this kind, of every scope. */
    @NotNull List<JsonNode> list() {
        return records.list(Map.of(KIND, kind));
    }

    void delete(@NotNull String recordId) {
        records.delete(recordId);
    }

    @NotNull String kind() {
        return kind;
    }
}
