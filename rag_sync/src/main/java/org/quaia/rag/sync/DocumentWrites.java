// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.Condition;
import org.quaia.core.clients.vector.VectorFilter.HasId;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.sync.FingerprintStore;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncScope;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toUnmodifiableSet;

/**
 * The writes of one document sync run to its collection and its fingerprints, each made only after the run verified that it still holds
 * its scope lock.
 */
public final class DocumentWrites {
    private final HeldLock lock;
    private final VectorIndex index;
    private final String collection;
    private final FingerprintStore fingerprints;

    DocumentWrites(@NotNull HeldLock lock, @NotNull VectorIndex index, @NotNull String collection, @NotNull FingerprintStore fingerprints) {
        this.lock = lock;
        this.index = index;
        this.collection = collection;
        this.fingerprints = fingerprints;
    }

    public @NotNull SyncScope scope() {
        return lock.scope();
    }

    /**
     * Replaces an item's stored parts in the order that survives a crash: the new parts are upserted, the previous points that are not
     * among them deleted, and the fingerprint, which names the new points, saved last.
     *
     * @throws LockLostException if another request took the lock over before one of the writes
     */
    public void replaceParts(@NotNull String itemKey, @NotNull List<Part> parts, @NotNull List<PointId> previousPointIds,
                             @NotNull Object fingerprint) {
        if (!parts.isEmpty()) {
            lock.verifyHolder();
            index.upsert(collection, parts.stream().map(Part::toIndexedRecord).toList());
        }
        var currentPointIds = parts.stream().map(Part::pointId).collect(toUnmodifiableSet());
        var stalePointIds = previousPointIds.stream().filter(pointId -> !currentPointIds.contains(pointId)).toList();
        if (!stalePointIds.isEmpty()) {
            lock.verifyHolder();
            index.deleteByIds(collection, stalePointIds);
        }
        saveFingerprint(itemKey, fingerprint);
    }

    /**
     * Sets the payload fields on the stored points without embedding anything; nothing is written when there are none.
     *
     * @throws LockLostException if another request took the lock over
     */
    public void setPayload(@NotNull Map<String, ?> fields, @NotNull List<PointId> pointIds) {
        if (!pointIds.isEmpty()) {
            lock.verifyHolder();
            index.setPayload(collection, fields, pointIds);
        }
    }

    /**
     * Removes a stored item: its points, of those only the ones that match every condition when there are any, then its fingerprint.
     *
     * @throws LockLostException if another request took the lock over
     */
    void remove(@NotNull String itemKey, @NotNull List<PointId> pointIds, @NotNull List<? extends Condition> within) {
        lock.verifyHolder();
        if (!pointIds.isEmpty()) {
            if (within.isEmpty()) {
                index.deleteByIds(collection, pointIds);
            } else {
                var conditions = Stream.concat(Stream.<Condition>of(new HasId(pointIds)), within.stream()).toList();
                index.deleteByFilter(collection, new VectorFilter(conditions, List.of()));
            }
        }
        fingerprints.delete(lock.scope(), itemKey);
    }

    /**
     * Stores the item's fingerprint, replacing the previous one.
     *
     * @throws LockLostException if another request took the lock over
     */
    public void saveFingerprint(@NotNull String itemKey, @NotNull Object fingerprint) {
        lock.verifyHolder();
        fingerprints.save(lock.scope(), itemKey, fingerprint);
    }
}
