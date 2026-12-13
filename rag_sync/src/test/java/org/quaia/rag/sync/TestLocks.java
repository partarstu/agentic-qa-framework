// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.mockito.stubbing.Answer;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncLockStore.SyncLockHeldException;
import org.quaia.core.clients.vector.sync.SyncScope;

import java.time.Duration;

import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A scope lock that a test's run holds and that the test takes over where it chooses, and the lock failures as the lock store raises
 * them, for the tests of the entry points that answer them.
 */
public final class TestLocks {
    private static final SyncScope SCOPE = new SyncScope("jira", "PROJ");

    private final SyncLockStore store;
    private final HeldLock lock;

    /** Holds the scope's lock in the records, as a run started without a token does. */
    TestLocks(MetadataRecords records, SyncScope scope) {
        this.store = lockStore(records);
        this.lock = store.holdForRun(scope, null);
    }

    HeldLock lock() {
        return lock;
    }

    /** Takes the lock over, as a request that finds it expired does, so the run's next holder check fails. */
    Void takeOver() {
        store.release(lock.scope(), lock.token());
        return null;
    }

    /** An answer that takes the lock over before it returns the value. */
    <T> Answer<T> takeOverAndAnswer(T value) {
        return _ -> {
            takeOver();
            return value;
        };
    }

    /** The failure of a run whose token no longer holds the lock of {@code jira:PROJ}. */
    public static LockLostException lockLost() {
        var locks = lockStore(new InMemoryMetadataRecords().mock);
        return catchThrowableOfType(LockLostException.class, () -> locks.holdForRun(SCOPE, "stale"));
    }

    /** The failure of a run without a token that finds {@code jira:PROJ} locked. */
    public static SyncLockHeldException lockHeld() {
        var locks = lockStore(new InMemoryMetadataRecords().mock);
        locks.acquire(SCOPE);
        return catchThrowableOfType(SyncLockHeldException.class, () -> locks.holdForRun(SCOPE, null));
    }

    private static SyncLockStore lockStore(MetadataRecords records) {
        return new SyncLockStore(records, Duration.ofHours(1), Duration.ofMinutes(5));
    }
}
