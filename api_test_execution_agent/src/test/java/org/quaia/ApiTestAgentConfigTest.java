// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Test;
import org.quaia.ApiTestAgentConfig.AuthType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

class ApiTestAgentConfigTest {

    @Test
    void testConfigAccessors() {
        var config = new ApiTestAgentConfig();

        assertThat(config.getTargetBaseUri()).isNotNull();
        assertThat(config.getProxyPort()).isNotNull();
        assertThat(config.getProxyHost()).isNotNull();
        assertThat(config.getRelaxedHttpsValidation()).isFalse();
        assertThat(config.getOutboundHostAllowlist()).isEmpty();
        assertThat(config.getUploadBaseDir()).isEmpty();
        assertThat(config.getTestDataFolder()).isEqualTo("test-data");
        assertThat(config.getApiSchemaFolder()).isEqualTo("schemas");
        assertThat(config.getDefaultContentType()).isEqualTo("application/json");
        assertThat(config.getDefaultAuthType()).isEqualTo(AuthType.NONE);
    }

    @Test
    void credentials_shouldBeReadFromTheVariablesTheirSettingsName() {
        var configured = withEnvironment(Map.of("API_USERNAME", "alice", "API_PASSWORD", "s3cret", "API_TOKEN", "tok-123",
                "API_KEY_NAME", "X-Api-Key", "API_KEY_VALUE", "key-456"));

        assertThat(configured.getBasicAuthUsername()).contains("alice");
        assertThat(configured.getBasicAuthPassword()).contains("s3cret");
        assertThat(configured.getBearerToken()).contains("tok-123");
        assertThat(configured.getApiKeyName()).contains("X-Api-Key");
        assertThat(configured.getApiKeyValue()).contains("key-456");
    }

    @Test
    void credentials_shouldBeReadFromTheVariableAConfiguredNameNames() {
        var configured = withEnvironment(Map.of("API_AUTH_BEARER_TOKEN_ENV", "OTHER_TOKEN", "OTHER_TOKEN", "other",
                "API_TOKEN", "default"));

        assertThat(configured.getBearerToken()).contains("other");
    }

    @Test
    void credentials_shouldBeEmpty_whenTheirVariableIsUnsetOrBlank_evenWithASystemPropertyOfThatName() {
        var configured = withEnvironment(Map.of("API_TOKEN", " "));
        System.setProperty("API_USERNAME", "from-property");
        try {
            assertThat(configured.getBearerToken()).isEmpty();
            assertThat(configured.getBasicAuthUsername()).isEmpty();
        } finally {
            System.clearProperty("API_USERNAME");
        }
    }

    @Test
    void getDefaultAuthType_shouldTakeTheTypeTheVariableNamesInAnyCase() {
        assertThat(withEnvironment(Map.of("API_DEFAULT_AUTH_TYPE", "Bearer")).getDefaultAuthType()).isEqualTo(AuthType.BEARER);
        assertThat(withEnvironment(Map.of("API_DEFAULT_AUTH_TYPE", "api_token")).getDefaultAuthType()).isEqualTo(AuthType.API_TOKEN);
    }

    @Test
    void getOutboundHostAllowlist_shouldBeTheTrimmedHostsInLowerCase_withoutBlankOnes() {
        var configured = withEnvironment(Map.of("API_OUTBOUND_HOST_ALLOWLIST", " API.Example.com, ,internal.test,"));

        assertThat(configured.getOutboundHostAllowlist()).containsExactlyInAnyOrder("api.example.com", "internal.test");
    }

    @Test
    void flags_shouldBeOnForOneOrT() {
        assertThat(withEnvironment(Map.of("API_RELAXED_HTTPS_VALIDATION", "1")).getRelaxedHttpsValidation()).isTrue();
        assertThat(withEnvironment(Map.of("API_RELAXED_HTTPS_VALIDATION", "T")).getRelaxedHttpsValidation()).isTrue();
        assertThat(withEnvironment(Map.of("API_RELAXED_HTTPS_VALIDATION", "off")).getRelaxedHttpsValidation()).isFalse();
    }

    private static ApiTestAgentConfig withEnvironment(Map<String, String> environment) {
        return new ApiTestAgentConfig(environment(environment));
    }

    @Test
    void configuredActionPrompts_shouldExplainTheStepAttributionOfTheContextData() {
        var config = new ApiTestAgentConfig();

        var prompts = List.of(
                loadSystemPrompt(config, "test_step/executor", config.getTestStepActionAgentPromptVersion(), "test_step_action_prompt.md"),
                loadSystemPrompt(config, "precondition/executor", config.getPreconditionAgentPromptVersion(), "precondition_execution_prompt.md"));

        assertThat(config.getTestStepActionAgentPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getPreconditionAgentPromptVersion()).isEqualTo("v1.0.0");
        assertThat(prompts).allSatisfy(prompt -> assertThat(prompt)
                .contains("## Test execution context data")
                .contains("tells whether that is the one being executed right now")
                .contains("Never resolve an indirect reference of the current precondition or test step")
                .contains("not even when exactly one earlier entry would fit")
                .contains("report a failure instead and name the missing data")
                // LangChain4j renders a system prompt as a template, so any double curly brace would demand a template variable.
                .doesNotContain("{{"));
    }
}
