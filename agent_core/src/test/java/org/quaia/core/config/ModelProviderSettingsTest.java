// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.withEnvironment;

class ModelProviderSettingsTest {

    @Test
    void toString_shouldLeaveOutEveryModelProviderEndpoint_sinceTheEndpointsAreSecrets() {
        var models = withEnvironment(Map.of("ANTHROPIC_ENDPOINT", "https://anthropic.endpoint.test/v1/",
                "GROQ_ENDPOINT", "https://groq.endpoint.test/v1/", "HCOMPANY_ENDPOINT", "https://hcompany.endpoint.test/v1/",
                "OPENAI_ENDPOINT", "https://openai.endpoint.test/v1/", "QWEN_ENDPOINT", "https://qwen.endpoint.test/v1/")).models();

        assertThat(models.qwen().endpoint()).isEqualTo("https://qwen.endpoint.test/v1/");
        assertThat(models.toString()).doesNotContain("endpoint.test");
    }
}
