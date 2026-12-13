// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BaseUiAgent.VisionBasedAgent;
import org.quaia.model.ImageContentCreator;

import static dev.langchain4j.data.message.ImageContent.DetailLevel.LOW;
import static dev.langchain4j.data.message.ImageContent.DetailLevel.MEDIUM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.model.ModelFactory.ProviderRoute.GEMINI_API;
import static org.quaia.core.model.ModelFactory.ProviderRoute.QWEN_ENDPOINT;

class BaseUiAgentTest {
    /**
     * Every agent which is sent a screenshot has to answer with its own image settings. Two agents are enough to prove the
     * contract picks up the settings of the agent it was asked, rather than a fixed set.
     */
    @Nested
    class VisionBasedAgentTests {
        private static final int BUDGET = 8294400;

        @Test
        @DisplayName("An agent reports the image settings configured for itself")
        void getImageContentCreator_shouldReportTheAgentsOwnSettings() {
            var config = mock(UiTestAgentConfig.class);
            when(config.getUiStateCheckAgentImageDetailLevel()).thenReturn(LOW);
            when(config.getUiStateCheckAgentModel()).thenReturn("qwen:Qwen/Qwen3.8-27B");
            when(config.getMaxModelImagePixels()).thenReturn(BUDGET);

            var creator = agent(UiStateCheckAgent.class).getImageContentCreator(config);

            assertThat(creator).isEqualTo(new ImageContentCreator(LOW, QWEN_ENDPOINT, BUDGET));
        }

        @Test
        @DisplayName("A different agent reports different settings from the same configuration")
        void getImageContentCreator_shouldReportEachAgentsSettingsSeparately() {
            var config = mock(UiTestAgentConfig.class);
            when(config.getUiStateCheckAgentImageDetailLevel()).thenReturn(LOW);
            when(config.getUiStateCheckAgentModel()).thenReturn("qwen:Qwen/Qwen3.8-27B");
            when(config.getTestStepVerificationAgentImageDetailLevel()).thenReturn(MEDIUM);
            when(config.getTestStepVerificationAgentModel()).thenReturn("google-gla:gemini-3.8-flash");
            when(config.getMaxModelImagePixels()).thenReturn(BUDGET);

            var uiStateCheck = agent(UiStateCheckAgent.class).getImageContentCreator(config);
            var verification = agent(UiTestStepVerificationAgent.class).getImageContentCreator(config);

            assertThat(uiStateCheck).isEqualTo(new ImageContentCreator(LOW, QWEN_ENDPOINT, BUDGET));
            assertThat(verification).isEqualTo(new ImageContentCreator(MEDIUM, GEMINI_API, BUDGET));
        }

        /** In production these are langchain4j proxies, which run the interface's default methods as written. */
        private static <T extends VisionBasedAgent> T agent(Class<T> agentType) {
            return mock(agentType, CALLS_REAL_METHODS);
        }
    }
}
