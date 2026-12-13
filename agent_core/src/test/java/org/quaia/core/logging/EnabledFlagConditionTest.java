// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import ch.qos.logback.classic.LoggerContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class EnabledFlagConditionTest {
    private static final String FILE_LOGGING = "(isNull(\"LOG_TO_FILE\") || isEnabled(\"LOG_TO_FILE\")) && !isEnabled(\"GOOGLE_CLOUD_LOGGING_ENABLED\")";

    @ParameterizedTest
    @CsvSource(nullValues = "unset", value = {
            "unset, unset, true",
            "True, unset, true",
            "1, False, true",
            "t, 0, true",
            "false, unset, false",
            "'', unset, false",
            "true, TRUE, false",
            "unset, t, false"})
    void evaluate_shouldTurnTheFileLogOnOnlyWhenLogToFileIsOnAndCloudLoggingIsOff(String logToFile, String cloudLogging,
                                                                                  boolean expected) {
        var context = new LoggerContext();
        if (logToFile != null) {
            context.putProperty("LOG_TO_FILE", logToFile);
        }
        if (cloudLogging != null) {
            context.putProperty("GOOGLE_CLOUD_LOGGING_ENABLED", cloudLogging);
        }
        var condition = new EnabledFlagCondition();
        condition.setContext(context);
        condition.setLocalPropertyContainer(context);
        condition.setExpression(FILE_LOGGING);
        condition.start();

        assertThat(condition.evaluate()).isEqualTo(expected);
    }
}
