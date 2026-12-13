// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Test;
import org.quaia.IncidentCreationAgentConfig.Priority;
import org.quaia.core.model.ModelFactory.ThinkingEffort;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;

class IncidentCreationAgentConfigTest {
    private final IncidentCreationAgentConfig config = new IncidentCreationAgentConfig();

    @Test
    void getExternalUrl_shouldJoinTheAgentBaseUrlAndTheServerPort_whenNoExternalPortIsConfigured() {
        assertThat(config.getStartPort()).isEqualTo(8007);
        assertThat(config.getExternalUrl()).isEqualTo("http://localhost:8007");
    }

    @Test
    void getExternalUrl_shouldUseTheConfiguredBaseUrlAndExternalPort() {
        var configured = withEnvironment(Map.of("AGENT_BASE_URL", "https://incident.example", "EXTERNAL_PORT", "443"));

        assertThat(configured.getExternalUrl()).isEqualTo("https://incident.example:443");
    }

    @Test
    void constructor_shouldLoadTheCardAndServerSettingsFromTheConfigurationFile() {
        assertThat(config.getHost()).isEqualTo("localhost");
        assertThat(config.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
        assertThat(config.getSourceUrl()).contains("https://github.com/partarstu/agentic-qa-framework");
    }

    @Test
    void constructor_shouldTakeTheDefaultsOfTheIncidentAgent() {
        assertThat(config.getAgentModelSettings().thinkingEffort()).isEqualTo(ThinkingEffort.MEDIUM);
        assertThat(config.getAgentModelSettings().maxOutputTokens()).isEqualTo(5000);
        assertThat(config.getMinSimilarityScore()).isEqualTo(0.75);
        assertThat(config.getPriorities()).containsExactly(new Priority("High", "immediate fix"), new Priority("Medium", "normal release"),
                new Priority("Low", "backlog"));
        assertThat(config.getTerminalStatuses())
                .containsExactly("Closed", "Done", "Duplicate", "Rejected", "Won't Fix", "Cannot Reproduce", "Resolved");
        assertThat(config.getJiraBugIssueType()).isEqualTo("Bug");
    }

    @Test
    void constructor_shouldTakeTheIssueTypeFromItsVariable() {
        var configured = withEnvironment(Map.of("JIRA_BUG_ISSUE_TYPE", "Defect"));

        assertThat(configured.getJiraBugIssueType()).isEqualTo("Defect");
    }

    @Test
    void constructor_shouldNoLongerReadTheIncidentSettingsUnderTheirFormerAgentPrefix() {
        var configured = withEnvironment(Map.of("INCIDENT_AGENT_MIN_SIMILARITY_SCORE", "0.1", "INCIDENT_AGENT_PRIORITY_VALUES", "P1",
                "INCIDENT_AGENT_TERMINAL_STATUSES", "Gone", "INCIDENT_DUPLICATE_DETECTION_AGENT_PROMPT_VERSION", "v9.9.9"));

        assertThat(configured.getMinSimilarityScore()).isEqualTo(0.75);
        assertThat(configured.getPriorities()).hasSize(3);
        assertThat(configured.getTerminalStatuses()).doesNotContain("Gone");
        assertThat(configured.getDuplicateDetectionPromptVersion()).isEqualTo("v1.0.0");
    }

    @Test
    void getAgentVersion_shouldTakeTheVersionVariableOfTheIncidentAgent() {
        assertThat(withEnvironment(Map.of("INCIDENT_CREATION_AGENT_VERSION", "1.6.1")).getAgentVersion()).isEqualTo("1.6.1");
    }

    @Test
    void getThinkingEffort_shouldTakeTheIncidentThinkingLevel_andNoneTurnsThinkingOff() {
        assertThat(withEnvironment(Map.of("INCIDENT_CREATION_THINKING_LEVEL", "none")).getAgentModelSettings().thinkingEffort()).isEqualTo(ThinkingEffort.NONE);
        assertThat(withEnvironment(Map.of("INCIDENT_CREATION_THINKING_LEVEL", "HIGH")).getAgentModelSettings().thinkingEffort()).isEqualTo(ThinkingEffort.HIGH);
    }

    @Test
    void constructor_shouldFailNamingTheVariable_whenTheThinkingLevelIsUnknown() {
        assertThatThrownBy(() -> withEnvironment(Map.of("INCIDENT_CREATION_THINKING_LEVEL", "extreme")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("INCIDENT_CREATION_THINKING_LEVEL");
    }

    @Test
    void getAgentMaxOutputTokens_shouldPreferTheAgentsOwnCapOverTheSharedOne() {
        var both = withEnvironment(Map.of("INCIDENT_CREATION_MAX_OUTPUT_TOKENS", "4096", "MAX_OUTPUT_TOKENS", "8192"));
        var sharedOnly = withEnvironment(Map.of("MAX_OUTPUT_TOKENS", "8192"));

        assertThat(both.getAgentModelSettings().maxOutputTokens()).isEqualTo(4096);
        assertThat(sharedOnly.getAgentModelSettings().maxOutputTokens()).isEqualTo(8192);
    }

    @Test
    void constructor_shouldFail_whenAnOutputCapIsNotPositive() {
        assertThatThrownBy(() -> withEnvironment(Map.of("INCIDENT_CREATION_MAX_OUTPUT_TOKENS", "0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("INCIDENT_CREATION_MAX_OUTPUT_TOKENS");
        assertThatThrownBy(() -> withEnvironment(Map.of("MAX_OUTPUT_TOKENS", "-1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MAX_OUTPUT_TOKENS");
    }

    @Test
    void getTerminalStatuses_shouldTrimTheStatusesAndDropTheBlankOnes() {
        var configured = withEnvironment(Map.of("INCIDENT_CREATION_TERMINAL_STATUSES", "Closed, Done,,Rejected "));

        assertThat(configured.getTerminalStatuses()).containsExactly("Closed", "Done", "Rejected");
    }

    @Test
    void constructor_shouldTakeTheConfiguredSimilarityAndPriorities() {
        var configured = withEnvironment(Map.of("INCIDENT_CREATION_MIN_SIMILARITY_SCORE", "0.9", "INCIDENT_CREATION_PRIORITY_VALUES",
                "P1:now"));

        assertThat(configured.getMinSimilarityScore()).isEqualTo(0.9);
        assertThat(configured.getPriorities()).containsExactly(new Priority("P1", "now"));
    }

    @Test
    void getPriorities_shouldSplitEachPairAtItsFirstColon_trimmingBothParts_andKeepABareValueWithoutADescription() {
        var configured = withEnvironment(Map.of("INCIDENT_CREATION_PRIORITY_VALUES",
                " High : immediate fix , Low,'10021':a:b,Medium:,"));

        assertThat(configured.getPriorities()).containsExactly(new Priority("High", "immediate fix"), new Priority("Low", null),
                new Priority("'10021'", "a:b"), new Priority("Medium", ""));
    }

    @Test
    void constructor_shouldTakeTheRunLimitsOfTheIncidentAgent() {
        assertThat(config.budgets().requestLimitPerTask()).hasValue(50);
        assertThat(config.budgets().toolCallsLimitPerTask()).hasValue(30);
        assertThat(config.budgets().tokenBudget()).isEqualTo(1_000_000);
    }

    @Test
    void getToolRetryPolicy_shouldAllowThreeRetriesOfAFailingToolWithoutATimeLimit() {
        var policy = config.getToolRetryPolicy();

        assertThat(policy.maxRetries()).isEqualTo(3);
        assertThat(policy.timeoutMillis()).isZero();
    }

    @Test
    void getAgentTokenBudget_shouldTakeTheTokenLimitPerTaskVariable() {
        assertThat(withEnvironment(Map.of("AGENT_TOKEN_BUDGET", "250000")).budgets().tokenBudget()).isEqualTo(250_000);
    }

    @Test
    void constructor_shouldTakeTheMetricNamesAndThePricesOfTheIncidentAgent() {
        assertThat(config.telemetry().meterName()).isEqualTo("quaia.gen_ai");
        assertThat(config.telemetry().serviceName()).isEqualTo("incident-creation-agent");
        assertThat(config.telemetry().modelPricing().costUsd("anthropic:claude-haiku-5-5", 1_000, 100, 10, 50))
                .hasValue((1_000 * 0.10 + 100 * 0.01 + 10 * 0.125 + 50 * 0.50) / 1_000_000);
        assertThat(config.telemetry().modelPricing().costUsd("google-gla:gemini-3.8-flash", 1_000, 0, 10, 50))
                .hasValue((1_000 * 0.75 + 10 * 0.75 + 50 * 3.75) / 1_000_000);
    }

    @Test
    void getModelPricing_shouldTakeThePricesVariable() {
        var configured = withEnvironment(Map.of("MODEL_PRICING", "{\"custom-model\": {\"input\": 1.0, \"output\": 2.0}}"));

        assertThat(configured.telemetry().modelPricing().costUsd("custom-model", 1_000_000, 0, 0, 0)).hasValue(1.0);
        assertThat(configured.telemetry().modelPricing().costUsd("claude-haiku-5-5", 1_000_000, 0, 0, 0)).isEmpty();
    }

    @Test
    void constructor_shouldSelectTheCurrentVersionOfBothPrompts() {
        assertThat(config.getAgentPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getDuplicateDetectionPromptVersion()).isEqualTo("v1.0.0");
    }

    @Test
    void constructor_shouldTakeThePromptVersionVariables() {
        var configured = withEnvironment(Map.of("INCIDENT_CREATION_AGENT_PROMPT_VERSION", "v1.1.0",
                "INCIDENT_CREATION_DUPLICATE_DETECTION_AGENT_PROMPT_VERSION", "v2.0.0"));

        assertThat(configured.getAgentPromptVersion()).isEqualTo("v1.1.0");
        assertThat(configured.getDuplicateDetectionPromptVersion()).isEqualTo("v2.0.0");
    }

    private static IncidentCreationAgentConfig withEnvironment(Map<String, String> environment) {
        return new IncidentCreationAgentConfig(environment(environment));
    }
}
