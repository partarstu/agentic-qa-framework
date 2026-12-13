// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;

class DocumentConversionConfigTest {

    @Test
    void settings_shouldHaveTheirDefaults() {
        var config = new DocumentConversionConfig(environment(Map.of()));

        assertThat(config.getTimeout()).isEqualTo(Duration.ofSeconds(120));
        assertThat(config.getConcurrency()).isEqualTo(1);
        assertThat(config.getMaxFileBytes()).isEqualTo(52_428_800L);
        assertThat(config.getMaxWorksheets()).isEqualTo(200);
        assertThat(config.getMaxPages()).isEqualTo(50);
        assertThat(config.getRenderDpi()).isEqualTo(150);
        assertThat(config.getMaxMarkdownCharacters()).isEqualTo(2_000_000);
        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
    }

    @Test
    void settings_shouldTakeTheConfiguredValues_underTheirVariables() {
        var config = new DocumentConversionConfig(environment(Map.of("CONVERSION_TIMEOUT_SECONDS", "30", "CONVERSION_CONCURRENCY", "4",
                "CONVERSION_MAX_FILE_BYTES", "1000", "CONVERSION_MAX_WORKSHEETS", "20", "CONVERSION_MAX_PAGES", "5",
                "CONVERSION_RENDER_DPI", "96", "CONVERSION_MAX_MARKDOWN_CHARACTERS", "500")));

        assertThat(config.getTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.getConcurrency()).isEqualTo(4);
        assertThat(config.getMaxFileBytes()).isEqualTo(1000L);
        assertThat(config.getMaxWorksheets()).isEqualTo(20);
        assertThat(config.getMaxPages()).isEqualTo(5);
        assertThat(config.getRenderDpi()).isEqualTo(96);
        assertThat(config.getMaxMarkdownCharacters()).isEqualTo(500);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONVERSION_TIMEOUT_SECONDS", "CONVERSION_CONCURRENCY", "CONVERSION_MAX_FILE_BYTES",
            "CONVERSION_MAX_WORKSHEETS", "CONVERSION_MAX_PAGES", "CONVERSION_RENDER_DPI", "CONVERSION_MAX_MARKDOWN_CHARACTERS"})
    void constructor_shouldRefuseASettingThatIsNotPositive(String variable) {
        assertThatThrownBy(() -> new DocumentConversionConfig(environment(Map.of(variable, "0"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("%s must be positive, but is 0".formatted(variable));
    }
}
