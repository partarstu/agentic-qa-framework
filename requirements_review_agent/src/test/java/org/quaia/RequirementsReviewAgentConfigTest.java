// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.model.ModelFactory.ThinkingEffort;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;

class RequirementsReviewAgentConfigTest {
    private final RequirementsReviewAgentConfig config = new RequirementsReviewAgentConfig();

    @Test
    void constructor_shouldServeOnTheReviewAgentsPort_andPublishTheBaseUrlWithIt() {
        assertThat(config.getStartPort()).isEqualTo(8001);
        assertThat(config.getExternalUrl()).isEqualTo("http://localhost:8001");
    }

    @Test
    void getExternalUrl_shouldUseTheConfiguredBaseUrlAndExternalPort() {
        var configured = withEnvironment(Map.of("AGENT_BASE_URL", "http://requirements_review", "PORT", "9001", "EXTERNAL_PORT", "443"));

        assertThat(configured.getStartPort()).isEqualTo(9001);
        assertThat(configured.getExternalUrl()).isEqualTo("http://requirements_review:443");
    }

    @Test
    void constructor_shouldTakeTheDefaultsOfTheReviewAgent() {
        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
        assertThat(config.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(config.getAgentModelSettings().thinkingEffort()).isEqualTo(ThinkingEffort.MEDIUM);
        assertThat(config.getFocusAreaCount()).isEqualTo(5);
        assertThat(config.budgets().requestLimitPerTask()).hasValue(50);
        assertThat(config.budgets().toolCallsLimitPerTask()).hasValue(30);
        assertThat(config.budgets().tokenBudget()).isEqualTo(1_000_000);
        assertThat(config.getSourceUrl()).contains("https://github.com/partarstu/agentic-qa-framework");
    }

    @Test
    void constructor_shouldTakeTheVariablesOfTheReviewAgent() {
        var configured = withEnvironment(Map.of("REQUIREMENTS_REVIEW_AGENT_VERSION", "1.8.2", "MODEL_NAME", "anthropic:claude-haiku-5-5",
                "REQUIREMENTS_REVIEW_THINKING_LEVEL", "none", "REQUIREMENTS_REVIEW_FOCUS_AREA_COUNT", "3",
                "AGENT_TOKEN_BUDGET", "250000"));

        assertThat(configured.getAgentVersion()).isEqualTo("1.8.2");
        assertThat(configured.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(configured.getAgentModelSettings().thinkingEffort()).isEqualTo(ThinkingEffort.NONE);
        assertThat(configured.getFocusAreaCount()).isEqualTo(3);
        assertThat(configured.budgets().tokenBudget()).isEqualTo(250_000);
    }

    @Test
    void constructor_shouldFailNamingTheVariable_whenTheThinkingLevelIsUnknown() {
        assertThatThrownBy(() -> withEnvironment(Map.of("REQUIREMENTS_REVIEW_THINKING_LEVEL", "extreme")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("REQUIREMENTS_REVIEW_THINKING_LEVEL");
    }

    @Test
    void getAgentMaxOutputTokens_shouldPreferTheAgentsOwnCapOverTheSharedOne() {
        var both = withEnvironment(Map.of("REQUIREMENTS_REVIEW_MAX_OUTPUT_TOKENS", "4096", "MAX_OUTPUT_TOKENS", "8192"));
        var sharedOnly = withEnvironment(Map.of("MAX_OUTPUT_TOKENS", "8192"));

        assertThat(both.getAgentModelSettings().maxOutputTokens()).isEqualTo(4096);
        assertThat(sharedOnly.getAgentModelSettings().maxOutputTokens()).isEqualTo(8192);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REQUIREMENTS_REVIEW_MAX_OUTPUT_TOKENS", "MAX_OUTPUT_TOKENS", "REQUIREMENTS_REVIEW_FOCUS_AREA_COUNT"})
    void constructor_shouldFailNamingTheVariable_whenAPositiveSettingIsNotPositive(String variable) {
        assertThatThrownBy(() -> withEnvironment(Map.of(variable, "0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable);
    }

    @Test
    void constructor_shouldTakeThePromptVersionsAndLeaveRetrievalOff_byDefault() {
        assertThat(config.getAgentPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getFocusedReviewPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getMergePromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.isDocumentRetrievalEnabled()).isFalse();
    }

    @Test
    void constructor_shouldTakeThePromptVersionVariables() {
        var configured = withEnvironment(Map.of("REQUIREMENTS_REVIEW_AGENT_PROMPT_VERSION", "v2.0.0",
                "REQUIREMENTS_REVIEW_FOCUS_AGENT_PROMPT_VERSION", "v2.0.0", "REQUIREMENTS_REVIEW_MERGE_AGENT_PROMPT_VERSION", "v3.0.0"));

        assertThat(configured.getAgentPromptVersion()).isEqualTo("v2.0.0");
        assertThat(configured.getFocusedReviewPromptVersion()).isEqualTo("v2.0.0");
        assertThat(configured.getMergePromptVersion()).isEqualTo("v3.0.0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONFLUENCE_RETRIEVAL_ENABLED", "SHAREPOINT_RETRIEVAL_ENABLED"})
    void constructor_shouldEnableRetrieval_whenASourceIsOnWithTheEmbeddingService(String sourceSwitch) {
        var configured = withEnvironment(Map.of(sourceSwitch, "true", "EMBEDDING_SERVICE_URL", "http://embedding:8080"));

        assertThat(configured.isDocumentRetrievalEnabled()).isTrue();
    }

    @Test
    void constructor_shouldStopNamingTheSourceAndItsSwitch_whenConfluenceIsOnWithoutTheEmbeddingService() {
        assertThatThrownBy(() -> withEnvironment(Map.of("CONFLUENCE_RETRIEVAL_ENABLED", "true")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Confluence retrieval is enabled but EMBEDDING_SERVICE_URL is not configured. Disable "
                        + "CONFLUENCE_RETRIEVAL_ENABLED or configure the embedding service.");
    }

    @Test
    void constructor_shouldStopNamingTheSourceAndItsSwitch_whenSharePointIsOnWithoutTheEmbeddingService() {
        assertThatThrownBy(() -> withEnvironment(Map.of("SHAREPOINT_RETRIEVAL_ENABLED", "true")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SharePoint retrieval is enabled but EMBEDDING_SERVICE_URL is not configured. Disable "
                        + "SHAREPOINT_RETRIEVAL_ENABLED or configure the embedding service.");
    }

    private static RequirementsReviewAgentConfig withEnvironment(Map<String, String> environment) {
        return new RequirementsReviewAgentConfig(environment(environment));
    }
}
