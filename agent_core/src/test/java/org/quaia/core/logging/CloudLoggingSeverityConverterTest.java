// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class CloudLoggingSeverityConverterTest {

    private final CloudLoggingSeverityConverter converter = new CloudLoggingSeverityConverter();

    @Test
    void convert_shouldWriteWarnAsTheWarningSeverity() {
        assertThat(converter.convert(loggingEvent(Level.WARN))).isEqualTo("WARNING");
    }

    @Test
    void convert_shouldKeepTheNamesCloudLoggingShares() {
        assertThat(converter.convert(loggingEvent(Level.ERROR))).isEqualTo("ERROR");
        assertThat(converter.convert(loggingEvent(Level.INFO))).isEqualTo("INFO");
        assertThat(converter.convert(loggingEvent(Level.DEBUG))).isEqualTo("DEBUG");
    }

    @Test
    void convert_shouldWriteTraceAsTheDebugSeverity() {
        assertThat(converter.convert(loggingEvent(Level.TRACE))).isEqualTo("DEBUG");
    }

    private static LoggingEvent loggingEvent(Level level) {
        var event = new LoggingEvent();
        event.setLoggerContext((LoggerContext) LoggerFactory.getILoggerFactory());
        event.setLevel(level);
        event.setMessage("message");
        return event;
    }
}
