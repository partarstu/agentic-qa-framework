// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;

class RagSyncConfigTest {

    @Test
    void settings_shouldHaveTheirDefaults_whenNothingIsConfigured() {
        var config = new RagSyncConfig(environment(Map.of()));

        assertThat(config.ragSync().jobTaskTimeout()).isEqualTo(Duration.ofSeconds(3600));
        assertThat(config.ragSync().lockTtl()).isEqualTo(Duration.ofSeconds(3900));
        assertThat(config.ragSync().startAllowance()).isEqualTo(Duration.ofSeconds(300));
        assertThat(config.getChunkMaxTokens()).isEqualTo(512);
        assertThat(config.getCharactersPerToken()).isEqualTo(4);
        assertThat(config.getChunkCharacterBudget()).isEqualTo(2048);
        assertThat(config.getMaxAttachmentBytes()).isEqualTo(104_857_600L);
        assertThat(config.getMaxPagesPerDocument()).isEqualTo(200);
        assertThat(config.getRenderDpi()).isEqualTo(150);
        assertThat(config.getMaxImageDimension()).isEqualTo(4096);
        assertThat(config.getOcrTextThresholdCharacters()).isEqualTo(20);
        assertThat(config.getOcrLanguages()).isEqualTo("script/Latin");
    }

    @Test
    void settings_shouldTakeTheConfiguredValues_underTheirVariables() {
        var config = new RagSyncConfig(environment(Map.ofEntries(
                Map.entry("RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", "600"),
                Map.entry("RAG_SYNC_LOCK_TTL_SECONDS", "700"),
                Map.entry("RAG_SYNC_START_ALLOWANCE_SECONDS", "60"),
                Map.entry("RAG_CHUNK_MAX_TOKENS", "256"),
                Map.entry("RAG_MAX_ATTACHMENT_BYTES", "5000000000"),
                Map.entry("RAG_MAX_PAGES_PER_DOCUMENT", "10"),
                Map.entry("RAG_RENDER_DPI", "96"),
                Map.entry("RAG_MAX_IMAGE_DIMENSION", "2048"),
                Map.entry("RAG_OCR_TEXT_THRESHOLD_CHARACTERS", "5"),
                Map.entry("RAG_OCR_LANGUAGES", "eng+deu"))));

        assertThat(config.ragSync().jobTaskTimeout()).isEqualTo(Duration.ofSeconds(600));
        assertThat(config.ragSync().lockTtl()).isEqualTo(Duration.ofSeconds(700));
        assertThat(config.ragSync().startAllowance()).isEqualTo(Duration.ofSeconds(60));
        assertThat(config.getChunkMaxTokens()).isEqualTo(256);
        assertThat(config.getChunkCharacterBudget()).isEqualTo(1024);
        assertThat(config.getMaxAttachmentBytes()).isEqualTo(5_000_000_000L);
        assertThat(config.getMaxPagesPerDocument()).isEqualTo(10);
        assertThat(config.getRenderDpi()).isEqualTo(96);
        assertThat(config.getMaxImageDimension()).isEqualTo(2048);
        assertThat(config.getOcrTextThresholdCharacters()).isEqualTo(5);
        assertThat(config.getOcrLanguages()).isEqualTo("eng+deu");
    }

    @Test
    void getTestCaseIndexStatuses_shouldBeEveryStatusByDefault_andTheTrimmedConfiguredStatusesOtherwise() {
        assertThat(new RagSyncConfig(environment(Map.of())).getTestCaseIndexStatuses()).isEmpty();
        assertThat(new RagSyncConfig(environment(Map.of("TEST_CASE_INDEX_STATUSES", " Approved , ,Draft "))).getTestCaseIndexStatuses())
                .containsExactly("Approved", "Draft");
        assertThat(new RagSyncConfig(environment(Map.of("TEST_CASE_INDEX_STATUSES", " , ,"))).getTestCaseIndexStatuses()).isEmpty();
    }

    @Test
    void getOcrLanguages_shouldFallBackToTheDefault_whenTheVariableIsSetBlank() {
        var config = new RagSyncConfig(environment(Map.of("RAG_OCR_LANGUAGES", "")));

        assertThat(config.getOcrLanguages()).isEqualTo("script/Latin");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PORT", "RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", "RAG_SYNC_LOCK_TTL_SECONDS", "RAG_SYNC_START_ALLOWANCE_SECONDS",
            "RAG_CHUNK_MAX_TOKENS", "RAG_MAX_ATTACHMENT_BYTES", "RAG_MAX_PAGES_PER_DOCUMENT", "RAG_RENDER_DPI", "RAG_MAX_IMAGE_DIMENSION",
            "RAG_OCR_TEXT_THRESHOLD_CHARACTERS"})
    void constructor_shouldFail_whenANumericSettingIsSetBlank(String variable) {
        assertThatThrownBy(() -> new RagSyncConfig(environment(Map.of(variable, ""))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable.toLowerCase(Locale.ROOT).replace('_', '.'));
    }

    @Test
    void constructor_shouldFail_whenANumericSettingIsNoInteger() {
        assertThatThrownBy(() -> new RagSyncConfig(environment(Map.of("RAG_RENDER_DPI", "150dpi"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rag.render.dpi");
    }

    @Test
    void configuration_shouldCarryTheKeysAgentConfigRequiresAndTheServiceDefaults() {
        var config = new RagSyncConfig(environment(Map.of()));

        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
        assertThat(config.getHost()).isEqualTo("0.0.0.0");
        assertThat(config.getStartPort()).isEqualTo(8080);
    }

    @Test
    void getEgressWait_shouldDefaultToTwoMinutes_andTakeTheVariable_withANegativeValueAsZero() {
        assertThat(new RagSyncConfig(environment(Map.of())).getEgressWait()).isEqualTo(Duration.ofSeconds(120));
        assertThat(new RagSyncConfig(environment(Map.of("RAG_SYNC_EGRESS_WAIT_SECONDS", "30"))).getEgressWait())
                .isEqualTo(Duration.ofSeconds(30));
        assertThat(new RagSyncConfig(environment(Map.of("RAG_SYNC_EGRESS_WAIT_SECONDS", "-5"))).getEgressWait()).isZero();
    }
}
