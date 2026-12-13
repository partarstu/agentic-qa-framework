// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.quaia.ApiTestAgentConfig;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.a2aproject.sdk.jsonrpc.common.json.JsonUtil.toJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.contentOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApiAgentCardFactoryTest {

    @Test
    void agentCard_shouldPublishTheCardJson() throws Exception {
        var config = configured("2.3.1", "https://agent.example.test");

        var card = new ApiAgentCardFactory(config).agentCard();

        assertThat(toJson(card)).isEqualTo(contentOf(getClass().getResource("api_agent_card.json"), UTF_8));
    }

    @Test
    void agentCard_shouldDescribeModelVersionAndSkillThenEverySubAgentWithItsModel() {
        String agentUrl = "https://agent.example.test";
        var config = configured("1.0.0", agentUrl);

        AgentCard card = new ApiAgentCardFactory(config).agentCard();

        assertThat(card.name()).isEqualTo("API Test Execution Agent");
        assertThat(card.version()).isEqualTo("1.0.0");
        assertThat(card.supportedInterfaces()).singleElement()
                .satisfies(agentInterface -> assertThat(agentInterface.url()).isEqualTo(agentUrl));
        assertThat(card.description()).isEqualTo("""
                Model: google-gla:main-model<br>Version: 1.0.0<br>Skill: API Test Execution<br>Uses the following sub-agents:<br>\
                Test Step Action Agent — test-step-model<br>Precondition Action Agent — precondition-model""");
        assertThat(card.skills()).singleElement().satisfies(skill -> {
            assertThat(skill.id()).isEqualTo("api_test_execution");
            assertThat(skill.name()).isEqualTo("API Test Execution");
            assertThat(skill.description()).isEqualTo("Can execute API tests in a fully automated mode");
            assertThat(skill.tags()).containsExactly("qa");
        });
    }

    private static ApiTestAgentConfig configured(String version, String agentUrl) {
        ApiTestAgentConfig config = mock(ApiTestAgentConfig.class);
        when(config.getModelName()).thenReturn("google-gla:main-model");
        when(config.getTestStepActionAgentModel()).thenReturn("test-step-model");
        when(config.getPreconditionActionAgentModel()).thenReturn("precondition-model");
        when(config.getAgentVersion()).thenReturn(version);
        when(config.getExternalUrl()).thenReturn(agentUrl);
        return config;
    }
}
