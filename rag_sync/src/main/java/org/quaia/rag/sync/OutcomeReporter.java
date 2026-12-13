// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncOutcome;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.util.Objects;

/** Reports how a sync run ended as the scope's stored outcome, which the dashboard shows, without ever failing the run. */
@Singleton
final class OutcomeReporter {
    private final Provider<MetadataRecords> metadataRecords;

    @Inject
    OutcomeReporter(@NotNull Provider<MetadataRecords> metadataRecords) {
        this.metadataRecords = metadataRecords;
    }

    /** Reports a run that ended with its result, as {@code Sync <status>.} with its processed count. */
    void reportResult(@NotNull SyncSource source, @NotNull String scopeId, @NotNull SyncResult result) {
        report(source, scopeId, result.status(), "Sync %s.".formatted(result.status()), result.processedCount());
    }

    /** Reports a run that failed, with the error's message and nothing processed. */
    void reportFailure(@NotNull SyncSource source, @NotNull String scopeId, @NotNull Throwable error) {
        report(source, scopeId, SyncStatus.FAILED, Objects.toString(error.getMessage(), ""), 0);
    }

    private void report(SyncSource source, String scopeId, SyncStatus status, String message, int processedCount) {
        var scope = new SyncScope(source.value(), scopeId);
        new SyncOutcomeStore(metadataRecords.get()).write(scope, status, limited(message), processedCount, source.value());
    }

    private static String limited(String message) {
        if (message.codePointCount(0, message.length()) <= SyncOutcome.MAX_MESSAGE_LENGTH) {
            return message;
        }
        return message.substring(0, message.offsetByCodePoints(0, SyncOutcome.MAX_MESSAGE_LENGTH));
    }
}
