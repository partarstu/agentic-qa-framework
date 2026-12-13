// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AgentsInterfacesTest {

    @Test
    void testApiPreconditionActionAgentDefaults() {
        ApiPreconditionActionAgent agent = new ApiPreconditionActionAgent() {
            @Override
            public Result<String> execute(List<Content> userMessage) {
                return null;
            }
        };
        
        assertThat(agent.getAgentTaskDescription()).isEqualTo("Executing and verifying API test preconditions");
    }

    @Test
    void testApiTestStepActionAgentDefaults() {
        ApiTestStepActionAgent agent = new ApiTestStepActionAgent() {
            @Override
            public Result<String> execute(List<Content> userMessage) {
                return null;
            }
        };
        
        assertThat(agent.getAgentTaskDescription()).isEqualTo("Executing and verifying API test step actions");
    }
}
