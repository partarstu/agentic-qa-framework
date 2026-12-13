// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.mockito.invocation.InvocationOnMock;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;

import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/** The checked upsert of a mocked vector index as one batch: the check runs first, and the records are kept only when it passes. */
final class CheckedUpserts {
    private final List<IndexedRecord> written = new ArrayList<>();

    CheckedUpserts(VectorIndex index) {
        doAnswer(this::upsert).when(index).upsert(anyString(), anyList(), any(Runnable.class));
    }

    List<IndexedRecord> written() {
        return List.copyOf(written);
    }

    /** The upsert's answer, for a test that runs something around it. */
    Void upsert(InvocationOnMock call) {
        call.<Runnable>getArgument(2).run();
        written.addAll(call.getArgument(1));
        return null;
    }
}
