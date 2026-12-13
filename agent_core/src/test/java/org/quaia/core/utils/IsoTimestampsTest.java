// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class IsoTimestampsTest {

    @ParameterizedTest
    @CsvSource({
            "2026-11-16T08:05:03.120000Z, 2026-11-16T08:05:03.120000+00:00",
            "2026-11-16T08:05:03Z, 2026-11-16T08:05:03+00:00",
            "2026-01-02T03:04:05.000007Z, 2026-01-02T03:04:05.000007+00:00",
            "0999-01-02T03:04:05Z, 0999-01-02T03:04:05+00:00",
            "2026-01-02T03:04:05.000000999Z, 2026-01-02T03:04:05+00:00",
            "2026-01-02T03:04:05.123456789Z, 2026-01-02T03:04:05.123456+00:00"})
    void isoUtc_shouldWriteTheTimeToTheMicrosecond_leavingOutAZeroFraction(Instant time, String expected) {
        assertThat(IsoTimestamps.isoUtc(time)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-01-06T16:20:30.123, 2026-01-06T16:20:30.123000",
            "2026-01-06T16:20:30, 2026-01-06T16:20:30",
            "2026-01-06T16:20:30.000000999, 2026-01-06T16:20:30",
            "2026-01-06T16:20:30.100001999, 2026-01-06T16:20:30.100001"})
    void isoLocal_shouldWriteTheTimeToTheMicrosecondWithoutAnOffset_leavingOutAZeroFraction(LocalDateTime time, String expected) {
        assertThat(IsoTimestamps.isoLocal(time)).isEqualTo(expected);
    }
}
