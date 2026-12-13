// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.jetbrains.annotations.NotNull;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static java.nio.charset.StandardCharsets.UTF_8;

/** The stable hash of an item's raw content and the fields that shape its chunks, which tells a run whether the item changed. */
public final class ContentHash {
    /** The version of the normalization, chunking and rendering; a new version no longer matches a stored fingerprint. */
    public static final int INGESTION_SCHEMA_VERSION = 3;

    private static final String ALGORITHM = "SHA-256";
    private static final byte FIELD_SEPARATOR = 0;

    private ContentHash() {
    }

    /** The SHA-256 hex digest of the text's UTF-8 bytes followed by each field, every field after a zero byte. */
    public static @NotNull String of(@NotNull String rawContent, @NotNull String... fields) {
        return of(rawContent.getBytes(UTF_8), fields);
    }

    /** The SHA-256 hex digest of the bytes followed by each field's UTF-8 bytes, every field after a zero byte. */
    public static @NotNull String of(byte @NotNull [] rawContent, @NotNull String... fields) {
        var digest = newDigest();
        digest.update(rawContent);
        for (var field : fields) {
            digest.update(FIELD_SEPARATOR);
            digest.update(field.getBytes(UTF_8));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance(ALGORITHM);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK provides %s".formatted(ALGORITHM), e);
        }
    }
}
