// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncLockStore.SyncLockHeldException;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.SourceSync.SyncResult;

/** Runs one sync of one scope under the scope's lock and reports how it ended, for the sync job and the local sync service alike. */
@Singleton
public final class SyncRun {
    private static final int CLEAN_RUN = 0;
    private static final int RUN_WITH_ITEM_FAILURES = 2;

    private final RagSyncConfig config;
    private final Provider<MetadataRecords> metadataRecords;
    private final OutcomeReporter outcomeReporter;

    @Inject
    SyncRun(@NotNull RagSyncConfig config, @NotNull Provider<MetadataRecords> metadataRecords, @NotNull OutcomeReporter outcomeReporter) {
        this.config = config;
        this.metadataRecords = metadataRecords;
        this.outcomeReporter = outcomeReporter;
    }

    /**
     * Runs the sync of the request while holding its scope lock, which a run with a token confirms and a run without one acquires, and
     * reports the result, or the failure, as the scope's outcome.
     *
     * @param lockToken the holder token the orchestrator issued for the run, if any
     * @throws SyncLockHeldException if the run brought no token and another sync holds the lock
     * @throws LockLostException     if the run lost the lock to another request
     * @throws Error                 unchanged, e.g. an {@link OutOfMemoryError}, after its failure was reported too
     */
    public <R extends SyncRequest> @NotNull SyncResult run(@NotNull SourceSync<R> sync, @NotNull R request, @Nullable String lockToken) {
        SyncResult result;
        try {
            result = runLocked(sync, request, lockToken);
        } catch (RuntimeException | Error e) {
            reportFailure(sync.source(), request.scopeId(), e);
            throw e;
        }
        outcomeReporter.reportResult(sync.source(), request.scopeId(), result);
        return result;
    }

    private void reportFailure(SyncSource source, String scopeId, Throwable failure) {
        try {
            outcomeReporter.reportFailure(source, scopeId, failure);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /** The exit code of the sync job for a run that finished: 0 when it completed cleanly, 2 when it finished with item failures. */
    public static int exitCode(@NotNull SyncResult result) {
        return result.status() == SyncStatus.COMPLETED ? CLEAN_RUN : RUN_WITH_ITEM_FAILURES;
    }

    private <R extends SyncRequest> SyncResult runLocked(SourceSync<R> sync, R request, @Nullable String lockToken) {
        var lockStore = new SyncLockStore(metadataRecords.get(), config.ragSync().lockTtl(), config.ragSync().startAllowance());
        try (var lock = lockStore.holdForRun(new SyncScope(sync.source().value(), request.scopeId()), lockToken)) {
            return sync.sync(request, lock);
        }
    }
}
