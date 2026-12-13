// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;

class EmbeddingConfigTest {

    @Test
    void constructor_shouldTakeTheDefaults_whenNothingIsConfigured() {
        var config = new EmbeddingConfig();

        assertThat(config.getStartPort()).isEqualTo(8080);
        assertThat(config.getHost()).isEqualTo("0.0.0.0");
        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
        assertThat(config.getTextModelName()).isEqualTo("google/embeddinggemma-2");
        assertThat(config.getTextModelPath()).isEqualTo(Path.of("local_models/embedding_model"));
        assertThat(config.getMaxTextLength()).isEqualTo(50_000);
        assertThat(config.getTokenBudget()).isEqualTo(7_000);
        assertThat(config.embeddingService().maxBatchSize()).isEqualTo(32);
        assertThat(config.getInternalServiceApiKey()).isEmpty();
    }

    @Test
    void constructor_shouldReadEverySettingFromItsEnvironmentVariable() {
        var config = new EmbeddingConfig(environment(Map.of(
                "PORT", "9090",
                "EMBEDDING_TEXT_MODEL", "google/other-model",
                "EMBEDDING_TEXT_MODEL_PATH", "/models/embedding",
                "EMBEDDING_MAX_TEXT_LENGTH", "1200",
                "EMBEDDING_TOKEN_BUDGET", "3000",
                "EMBEDDING_MAX_BATCH_SIZE", "4",
                "INTERNAL_SERVICE_API_KEY", "internal-key")));

        assertThat(config.getStartPort()).isEqualTo(9090);
        assertThat(config.getTextModelName()).isEqualTo("google/other-model");
        assertThat(config.getTextModelPath()).isEqualTo(Path.of("/models/embedding"));
        assertThat(config.getMaxTextLength()).isEqualTo(1200);
        assertThat(config.getTokenBudget()).isEqualTo(3000);
        assertThat(config.embeddingService().maxBatchSize()).isEqualTo(4);
        assertThat(config.getInternalServiceApiKey()).contains("internal-key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "fifty", "50000.0"})
    void constructor_shouldStopTheStart_whenTheTextLengthLimitIsBlankOrNoInteger(String configured) {
        assertThatThrownBy(() -> new EmbeddingConfig(environment(Map.of("EMBEDDING_MAX_TEXT_LENGTH", configured))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("embedding.max.text.length");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "many", "7000.0"})
    void constructor_shouldStopTheStart_whenTheTokenBudgetIsBlankOrNoInteger(String configured) {
        assertThatThrownBy(() -> new EmbeddingConfig(environment(Map.of("EMBEDDING_TOKEN_BUDGET", configured))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("embedding.token.budget");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1"})
    void constructor_shouldStopTheStart_whenTheTokenBudgetIsNotPositive(String configured) {
        assertThatThrownBy(() -> new EmbeddingConfig(environment(Map.of("EMBEDDING_TOKEN_BUDGET", configured))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The embedding token budget must be positive, but is %s.".formatted(configured));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void textModelName_shouldTakeTheDefault_whenTheVariableIsBlank(String blank) {
        assertThat(new EmbeddingConfig(environment(Map.of("EMBEDDING_TEXT_MODEL", blank))).getTextModelName()).isEqualTo("google/embeddinggemma-2");
    }
}
