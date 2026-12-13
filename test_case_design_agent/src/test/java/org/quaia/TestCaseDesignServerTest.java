// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import dev.langchain4j.model.chat.ChatModel;
import io.avaje.inject.BeanScope;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.quaia.a2a.TestCaseDesignTaskExecutor;
import org.quaia.core.AbstractServer;
import org.quaia.core.AgentConfig;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.design.DesignPublisher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestCaseDesignServerTest {
    @Test
    void beanScope_shouldWireTheServerWithTheDesignAgentsCardExecutorAndPublisher() {
        var config = new TestCaseDesignAgentConfig();
        var model = new GenAiModel(mock(ChatModel.class));
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(model);

        try (var scope = BeanScope.builder()
                .bean(TestCaseDesignAgentConfig.class, config)
                .bean(AgentConfig.class, config)
                .bean(ModelFactory.class, modelFactory)
                .build()) {
            assertThat(scope.get(AgentCard.class).name()).isEqualTo("Test Case Design Agent");
            assertThat(scope.get(TestCaseDesignTaskExecutor.class)).isNotNull();
            assertThat(scope.get(AbstractServer.class)).isNotNull();
            assertThat(scope.get(DesignPublisher.class)).isNotNull();
        }
    }
}
