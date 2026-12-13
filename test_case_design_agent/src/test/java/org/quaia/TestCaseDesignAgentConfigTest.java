// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.dto.ReviewFinding.FindingSeverity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.HIGH;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.LOW;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.NONE;

class TestCaseDesignAgentConfigTest {
    private final TestCaseDesignAgentConfig config = new TestCaseDesignAgentConfig();

    @Test
    void constructor_shouldServeOnTheDesignAgentsPort_andPublishTheBaseUrlWithIt() {
        assertThat(config.getStartPort()).isEqualTo(8005);
        assertThat(config.getExternalUrl()).isEqualTo("http://localhost:8005");
    }

    @Test
    void getExternalUrl_shouldUseTheConfiguredBaseUrlAndExternalPort() {
        var configured = withEnvironment(Map.of("AGENT_BASE_URL", "http://test_case_design", "PORT", "9005", "EXTERNAL_PORT", "443"));

        assertThat(configured.getStartPort()).isEqualTo(9005);
        assertThat(configured.getExternalUrl()).isEqualTo("http://test_case_design:443");
    }

    @Test
    void constructor_shouldTakeTheDefaultsOfTheDesignAgent() {
        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
        assertThat(config.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(config.getAgentModelSettings().thinkingEffort()).isEqualTo(HIGH);
        assertThat(config.getAgentModelSettings().maxOutputTokens()).isEqualTo(config.models().maxOutputTokens());
        assertThat(config.getAgentPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getGenerationPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getReviewPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getClassificationPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getMaxIterations()).isEqualTo(4);
        assertThat(config.getFixMinSeverity()).isEqualTo(FindingSeverity.MEDIUM);
        assertThat(config.getSourceUrl()).contains("https://github.com/partarstu/agentic-qa-framework");
        assertThat(config.getTestCaseDuplicateMinScore()).isEqualTo(0.85);
        assertThat(config.getTestCaseDuplicateMaxCandidates()).isEqualTo(5);
    }

    @Test
    void constructor_shouldTakeTheDuplicateSearchSettingsFromTheirVariables() {
        var configured = withEnvironment(Map.of("TEST_CASE_DUPLICATE_MIN_SCORE", "0.9", "TEST_CASE_DUPLICATE_MAX_CANDIDATES", "3"));

        assertThat(configured.getTestCaseDuplicateMinScore()).isEqualTo(0.9);
        assertThat(configured.getTestCaseDuplicateMaxCandidates()).isEqualTo(3);
    }

    @Test
    void constructor_shouldGiveTheDesignTheSharedBudgetSetting_withTheModulesDefault_andNoRequestLimit() {
        var configured = withEnvironment(Map.of("AGENT_TOKEN_BUDGET", "250000"));
        var removedSetting = withEnvironment(Map.of("TEST_CASE_DESIGN_TOTAL_TOKENS_LIMIT", "250000"));

        assertThat(config.budgets().tokenBudget()).isEqualTo(4_000_000);
        assertThat(configured.budgets().tokenBudget()).isEqualTo(250_000);
        assertThat(removedSetting.budgets().tokenBudget()).isEqualTo(4_000_000);
        assertThat(config.budgets().toolCallsLimitPerTask()).hasValue(150);
        assertThat(config.budgets().requestLimitPerTask()).isEmpty();
        assertThat(config.budgets().executionTimeBudgetSeconds()).isEqualTo(3360);
    }

    @Test
    void constructor_shouldGiveEverySubAgentHighThinkingAndTheSharedOutputCap_byDefault() {
        var shared = new ModelSettings(HIGH, config.models().maxOutputTokens());

        assertThat(config.getGenerationModelSettings()).isEqualTo(shared);
        assertThat(config.getReviewModelSettings()).isEqualTo(shared);
        assertThat(config.getClassificationModelSettings()).isEqualTo(shared);
    }

    @Test
    void constructor_shouldTakeTheVariablesOfTheDesignAgent() {
        var configured = withEnvironment(Map.ofEntries(
                Map.entry("TEST_CASE_DESIGN_AGENT_VERSION", "1.6.2"),
                Map.entry("MODEL_NAME", "anthropic:claude-haiku-5-5"),
                Map.entry("TEST_CASE_DESIGN_THINKING_LEVEL", "none"),
                Map.entry("TEST_CASE_DESIGN_MAX_OUTPUT_TOKENS", "4096"),
                Map.entry("TEST_CASE_DESIGN_MAX_ITERATIONS", "2"),
                Map.entry("TEST_CASE_DESIGN_FIX_MIN_SEVERITY", " HIGH "),
                Map.entry("AGENT_TOKEN_BUDGET", "250000"),
                Map.entry("TEST_CASE_GENERATION_AGENT_PROMPT_VERSION", "v1.1.0"),
                Map.entry("TEST_CASE_REVIEW_AGENT_PROMPT_VERSION", "v1.2.0"),
                Map.entry("TEST_CASE_CLASSIFICATION_AGENT_PROMPT_VERSION", "v1.3.0")));

        assertThat(configured.getAgentVersion()).isEqualTo("1.6.2");
        assertThat(configured.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(configured.getAgentModelSettings().thinkingEffort()).isEqualTo(NONE);
        assertThat(configured.getAgentModelSettings().maxOutputTokens()).isEqualTo(4096);
        assertThat(configured.getMaxIterations()).isEqualTo(2);
        assertThat(configured.getFixMinSeverity()).isEqualTo(FindingSeverity.HIGH);
        assertThat(configured.budgets().tokenBudget()).isEqualTo(250_000);
        assertThat(configured.getGenerationPromptVersion()).isEqualTo("v1.1.0");
        assertThat(configured.getReviewPromptVersion()).isEqualTo("v1.2.0");
        assertThat(configured.getClassificationPromptVersion()).isEqualTo("v1.3.0");
    }

    @Test
    void constructor_shouldTakeTheOwnSettingsOfEverySubAgent() {
        var configured = withEnvironment(Map.of(
                "TEST_CASE_GENERATION_THINKING_LEVEL", "high", "TEST_CASE_GENERATION_MAX_OUTPUT_TOKENS", "1000",
                "TEST_CASE_REVIEW_THINKING_LEVEL", "none", "MAX_OUTPUT_TOKENS", "3000",
                "TEST_CASE_CLASSIFICATION_THINKING_LEVEL", "LOW", "TEST_CASE_CLASSIFICATION_MAX_OUTPUT_TOKENS", "500"));

        assertThat(configured.getGenerationModelSettings()).isEqualTo(new ModelSettings(HIGH, 1000));
        assertThat(configured.getReviewModelSettings()).isEqualTo(new ModelSettings(NONE, 3000));
        assertThat(configured.getClassificationModelSettings()).isEqualTo(new ModelSettings(LOW, 500));
        assertThat(configured.getAgentModelSettings().thinkingEffort()).isEqualTo(HIGH);
        assertThat(configured.getAgentModelSettings().maxOutputTokens()).isEqualTo(3000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"urgent", "", "none"})
    void constructor_shouldStopNamingTheVariableAndTheSeverities_whenTheFixSeverityIsUnknown(String value) {
        assertThatThrownBy(() -> withEnvironment(Map.of("TEST_CASE_DESIGN_FIX_MIN_SEVERITY", value)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("TEST_CASE_DESIGN_FIX_MIN_SEVERITY")
                .hasMessageContaining("[low, medium, high, critical]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEST_CASE_DESIGN_MAX_ITERATIONS", "TEST_CASE_DESIGN_MAX_OUTPUT_TOKENS",
            "TEST_CASE_GENERATION_MAX_OUTPUT_TOKENS", "TEST_CASE_REVIEW_MAX_OUTPUT_TOKENS", "TEST_CASE_CLASSIFICATION_MAX_OUTPUT_TOKENS"})
    void constructor_shouldFailNamingTheVariable_whenAPositiveSettingIsNotPositive(String variable) {
        assertThatThrownBy(() -> withEnvironment(Map.of(variable, "0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEST_CASE_DESIGN_THINKING_LEVEL", "TEST_CASE_GENERATION_THINKING_LEVEL", "TEST_CASE_REVIEW_THINKING_LEVEL",
            "TEST_CASE_CLASSIFICATION_THINKING_LEVEL"})
    void constructor_shouldFailNamingTheVariable_whenAThinkingLevelIsUnknown(String variable) {
        assertThatThrownBy(() -> withEnvironment(Map.of(variable, "extreme")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable);
    }

    private static TestCaseDesignAgentConfig withEnvironment(Map<String, String> environment) {
        return new TestCaseDesignAgentConfig(environment(environment));
    }
}
