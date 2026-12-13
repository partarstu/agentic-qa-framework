// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import com.google.common.primitives.Ints;
import org.jetbrains.annotations.NotNull;
import org.quaia.rag.extraction.DocumentExtractor;

import java.util.function.IntFunction;

/** Admits a document item for ingestion: its type must be one the extractor reads, and its listed and downloaded size within the limit. */
public final class ItemAdmission {
    private final DocumentExtractor extractor;
    private final long maxBytes;

    public ItemAdmission(@NotNull DocumentExtractor extractor, long maxBytes) {
        this.extractor = extractor;
        this.maxBytes = maxBytes;
    }

    /** Whether an item was admitted with its content, or why it is skipped. */
    public sealed interface Admission {
    }

    public record Admitted(byte @NotNull [] content) implements Admission {
    }

    /** An item whose type is not ingested; an error when the item could be ingested but the deployment lacks what it needs. */
    public record UnsupportedType(@NotNull String reason, boolean isError) implements Admission {
    }

    public record TooLarge(long size, long limit, boolean isDownloaded) implements Admission {
        /** The size against the limit, as {@code is <size> bytes[ once downloaded], exceeding the <limit>-byte limit}. */
        public @NotNull String description() {
            return "is %d bytes%s, exceeding the %d-byte limit".formatted(size, isDownloaded ? " once downloaded" : "", limit);
        }
    }

    /**
     * Checks the item's type and listed size, and only then downloads it, reading at most one byte beyond the limit, to check the size
     * of its content.
     *
     * @param download reads the item's content, given the most bytes it needs to read
     */
    public @NotNull Admission admit(@NotNull String name, long listedSize, @NotNull IntFunction<byte[]> download) {
        var skipReason = extractor.skipReason(name);
        if (skipReason.isPresent()) {
            return new UnsupportedType(skipReason.get().description(), skipReason.get().isError());
        }
        if (listedSize > maxBytes) {
            return new TooLarge(listedSize, maxBytes, false);
        }
        var content = download.apply(Ints.saturatedCast(maxBytes + 1));
        if (content.length > maxBytes) {
            return new TooLarge(content.length, maxBytes, true);
        }
        return new Admitted(content);
    }
}
