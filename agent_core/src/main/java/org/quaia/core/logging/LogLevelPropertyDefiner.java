// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import ch.qos.logback.core.PropertyDefinerBase;

import java.util.Locale;
import java.util.Map;

/**
 * Logback property definer which turns the configured log level, named as the QuAIA services name it ({@code WARNING},
 * {@code CRITICAL} and the others in any case), into the logback level; an unknown name is reported and gives {@code INFO}.
 */
public class LogLevelPropertyDefiner extends PropertyDefinerBase {
    private static final String DEFAULT_LEVEL = "INFO";
    private static final Map<String, String> LOGBACK_LEVELS = Map.of(
            "CRITICAL", "ERROR",
            "FATAL", "ERROR",
            "ERROR", "ERROR",
            "WARNING", "WARN",
            "WARN", "WARN",
            "INFO", "INFO",
            "DEBUG", "DEBUG",
            "NOTSET", "ALL");

    private String level = DEFAULT_LEVEL;

    public void setLevel(String level) {
        this.level = level;
    }

    @Override
    public String getPropertyValue() {
        var logbackLevel = LOGBACK_LEVELS.get(level.strip().toUpperCase(Locale.ROOT));
        if (logbackLevel == null) {
            addError("Unknown log level '%s'; one of %s is expected, so %s is used".formatted(level, LOGBACK_LEVELS.keySet(), DEFAULT_LEVEL));
            return DEFAULT_LEVEL;
        }
        return logbackLevel;
    }
}
