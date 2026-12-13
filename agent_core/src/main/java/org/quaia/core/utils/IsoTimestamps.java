// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.jetbrains.annotations.NotNull;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

import static java.time.ZoneOffset.UTC;

/** The form of the times in answers and stored records that other services read as ISO-8601 text. */
public final class IsoTimestamps {
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");
    private static final String UTC_OFFSET = "+00:00";
    private static final int NANOS_PER_MICRO = 1000;

    private IsoTimestamps() {
    }

    /** The time in UTC to the microsecond, as {@code 2026-11-16T08:05:03.120000+00:00}, the fraction left out when it is zero. */
    public static @NotNull String isoUtc(@NotNull Instant time) {
        return "%s%s".formatted(isoLocal(LocalDateTime.ofInstant(time, UTC)), UTC_OFFSET);
    }

    /** A time without a zone to the microsecond, as {@code 2026-11-16T08:05:03.120000}, the fraction left out when it is zero. */
    public static @NotNull String isoLocal(@NotNull LocalDateTime time) {
        var micros = time.truncatedTo(ChronoUnit.MICROS).getNano() / NANOS_PER_MICRO;
        var fraction = micros == 0 ? "" : ".%06d".formatted(micros);
        return "%s%s".formatted(SECONDS.format(time), fraction);
    }
}
