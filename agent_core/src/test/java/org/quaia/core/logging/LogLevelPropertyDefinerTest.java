// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.status.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class LogLevelPropertyDefinerTest {

    @ParameterizedTest
    @CsvSource({"DEBUG, DEBUG", "info, INFO", "WARNING, WARN", "warn, WARN", "ERROR, ERROR", "CRITICAL, ERROR", "FATAL, ERROR",
            "NOTSET, ALL"})
    void getPropertyValue_shouldGiveTheLogbackLevelOfTheConfiguredLevelName(String configured, String expected) {
        assertThat(definerFor(configured, new LoggerContext()).getPropertyValue()).isEqualTo(expected);
    }

    @Test
    void getPropertyValue_shouldReportAnUnknownLevelAndGiveInfo() {
        var context = new LoggerContext();

        assertThat(definerFor("VERBOSE", context).getPropertyValue()).isEqualTo("INFO");
        assertThat(context.getStatusManager().getCopyOfStatusList())
                .anySatisfy(status -> {
                    assertThat(status.getLevel()).isEqualTo(Status.ERROR);
                    assertThat(status.getMessage()).contains("VERBOSE");
                });
    }

    private static LogLevelPropertyDefiner definerFor(String level, LoggerContext context) {
        var definer = new LogLevelPropertyDefiner();
        definer.setContext(context);
        definer.setLevel(level);
        return definer;
    }
}
