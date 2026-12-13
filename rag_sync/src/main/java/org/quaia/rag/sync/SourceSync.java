// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;

/** The sync of one source for one request, which {@link SyncRun} runs while it holds the scope lock of the request. */
public sealed interface SourceSync<R extends SyncRequest> permits ConfluenceSync, JiraSync, SharePointSync, TestCaseSync {

    /** The source, whose value is the sync type of its outcomes and the first part of its scope keys. */
    @NotNull SyncSource source();

    /**
     * Syncs the scope of the request into the vector database, verifying the lock before each write.
     *
     * @throws LockLostException if another request took the lock over
     */
    @NotNull SyncResult sync(@NotNull R request, @NotNull HeldLock lock);

    /** The result of one sync run. */
    record SyncResult(@NotNull SyncStatus status, int processedCount) {
    }
}
