// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.guard;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.environment;

class PromptGuardConfigTest {

    @Test
    void getModelPath_shouldDefaultToTheModelDirectoryUnderTheWorkingDirectory() {
        assertThat(new PromptGuardConfig(environment(Map.of())).getModelPath()).isEqualTo(Path.of("local_models", "prompt_detection_model"));
    }

    @Test
    void getModelPath_shouldBeReadFromItsEnvironmentVariable() {
        var config = new PromptGuardConfig(environment(Map.of("PROMPT_INJECTION_DETECTION_MODEL_PATH", "/models/guard")));

        assertThat(config.getModelPath()).isEqualTo(Path.of("/models/guard"));
    }

    @Test
    void getStartPortAndHost_shouldDefaultTo8080OnEveryInterface() {
        var config = new PromptGuardConfig(environment(Map.of()));

        assertThat(config.getStartPort()).isEqualTo(8080);
        assertThat(config.getHost()).isEqualTo("0.0.0.0");
    }

    @Test
    void getStartPort_shouldBeReadFromPort() {
        assertThat(new PromptGuardConfig(environment(Map.of("PORT", "9123"))).getStartPort()).isEqualTo(9123);
    }

    @Test
    void getInternalServiceApiKey_shouldBeUnsetByDefault_andReadFromItsEnvironmentVariable() {
        assertThat(new PromptGuardConfig(environment(Map.of())).getInternalServiceApiKey()).isEmpty();
        assertThat(new PromptGuardConfig(environment(Map.of("INTERNAL_SERVICE_API_KEY", "internal-key"))).getInternalServiceApiKey()).contains("internal-key");
    }

    @Test
    void getAgentVersion_shouldContinueTheServicesVersionLine() {
        assertThat(new PromptGuardConfig(environment(Map.of())).getAgentVersion()).isEqualTo("1.0.0");
    }
}
