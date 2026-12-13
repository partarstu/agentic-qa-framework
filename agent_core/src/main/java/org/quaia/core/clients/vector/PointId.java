// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;

/** The id of a point in a vector collection: an unsigned 64-bit integer or a UUID, the only two kinds Qdrant accepts. */
public sealed interface PointId permits PointId.Numeric, PointId.Uuid {

    static @NotNull PointId of(long value) {
        return new Numeric(BigInteger.valueOf(value));
    }

    static @NotNull PointId of(@NotNull UUID value) {
        return new Uuid(value);
    }

    /** The name-based UUID (version 5, URL namespace) of a name, which is how every QuAIA service derives a deterministic point id. */
    static @NotNull PointId nameBased(@NotNull String name) {
        return Uuid.nameBased(name);
    }

    /**
     * Reads a point id as Qdrant writes it: a number, or a string holding a UUID.
     *
     * @throws IllegalArgumentException if the value is neither
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static @NotNull PointId fromJson(@NotNull JsonNode value) {
        if (value.isIntegralNumber()) {
            return new Numeric(value.bigIntegerValue());
        }
        if (value.isTextual()) {
            return new Uuid(UUID.fromString(value.asText()));
        }
        throw new IllegalArgumentException("'%s' is no point id".formatted(value));
    }

    /** An unsigned 64-bit integer id. */
    record Numeric(@JsonValue @NotNull BigInteger value) implements PointId {
        private static final BigInteger MAX_VALUE = BigInteger.ONE.shiftLeft(Long.SIZE).subtract(BigInteger.ONE);

        public Numeric {
            if (value.signum() < 0 || value.compareTo(MAX_VALUE) > 0) {
                throw new IllegalArgumentException("A numeric point id must be an unsigned 64-bit integer, but is %s".formatted(value));
            }
        }

        @Override
        public @NotNull String toString() {
            return value.toString();
        }
    }

    /** A UUID id. */
    record Uuid(@JsonValue @NotNull UUID value) implements PointId {
        private static final UUID URL_NAMESPACE = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");
        private static final int UUID_BYTES = 16;

        private static Uuid nameBased(String name) {
            try {
                // RFC 9562 defines name-based UUIDs (version 5) on SHA-1.
                // nosemgrep: java.lang.security.audit.crypto.use-of-sha1.use-of-sha1
                var digest = MessageDigest.getInstance("SHA-1");
                digest.update(ByteBuffer.allocate(UUID_BYTES)
                        .putLong(URL_NAMESPACE.getMostSignificantBits())
                        .putLong(URL_NAMESPACE.getLeastSignificantBits())
                        .array());
                var hash = ByteBuffer.wrap(digest.digest(name.getBytes(UTF_8)));
                long mostSignificant = (hash.getLong() & ~0xF000L) | 0x5000L;
                long leastSignificant = (hash.getLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
                return new Uuid(new UUID(mostSignificant, leastSignificant));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-1 is not available in this JDK", e);
            }
        }

        @Override
        public @NotNull String toString() {
            return value.toString();
        }
    }
}
