// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.junit.jupiter.api.Test;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.utils.JsonMappers;
import org.quaia.rag.sync.SourceSync.SyncResult;

import static org.assertj.core.api.Assertions.assertThat;

class SourceSyncTest {

    @Test
    void toJson_shouldWriteOnlyTheStatusAndTheProcessedCount() {
        var json = JsonMappers.toJson(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 3));

        assertThat(json).isEqualTo("{\"status\":\"completed_with_errors\",\"processedCount\":3}");
    }
}
