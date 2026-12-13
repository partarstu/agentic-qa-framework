// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;

import java.util.Collection;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;

/** How the sync of one item of a document source ended. */
public enum ItemOutcome {
    /** Its points or its fingerprint's metadata were written. */
    PROCESSED,
    /** Nothing about it changed, or nothing had to be written for it. */
    UNCHANGED,
    /** It cannot be ingested, e.g. for its type or size; no failure. */
    SKIPPED,
    /** Its sync failed; its fingerprint stays as it was, so the next run tries again. */
    FAILED;

    public static @NotNull ItemOutcome processedIf(boolean changed) {
        return changed ? PROCESSED : UNCHANGED;
    }

    /** How many items of one run were processed, skipped and failed. */
    record ItemTally(int processed, int skipped, int failed) {

        static @NotNull ItemTally of(@NotNull Collection<ItemOutcome> outcomes) {
            return new ItemTally(count(outcomes, ItemOutcome.PROCESSED), count(outcomes, ItemOutcome.SKIPPED),
                    count(outcomes, ItemOutcome.FAILED));
        }

        private static int count(Collection<ItemOutcome> outcomes, ItemOutcome outcome) {
            return (int) outcomes.stream().filter(each -> each == outcome).count();
        }
    }

    /** Isolates the work on one item of a run: its failure fails only that item, while a lost lock and a cancelled run end the run. */
    static final class ItemIsolation {
        private ItemIsolation() {
        }

        /**
         * Syncs the item, turning a failure into {@link ItemOutcome#FAILED} once it is reported.
         *
         * @param item names the item in the failure of a cancelled run
         * @throws LockLostException if another request took the lock over
         */
        static ItemOutcome isolated(String item, Supplier<ItemOutcome> sync, Consumer<RuntimeException> reportFailure) {
            try {
                return sync.get();
            } catch (LockLostException e) {
                throw e;
            } catch (RuntimeException e) {
                rethrowIfCancelled("The sync of %s".formatted(item), e);
                reportFailure.accept(e);
                return ItemOutcome.FAILED;
            }
        }
    }
}
