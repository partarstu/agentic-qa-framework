// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.TextContent;
import org.junit.jupiter.api.Test;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.tools.TestContextDataTools;
import org.quaia.tools.ApiAssertionTools;
import org.quaia.tools.ApiRequestTools;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

class ApiAgentsBeanFactoryTest {
    private final FakeChatModel model = new FakeChatModel((_, _, _) ->
            new ScriptedToolCall("interruptExecution", "{\"reason\": \"the target system is not configured\"}"));

    @Test
    void beanMethods_shouldBuildAgentsThatOfferTheInterruptionToolOnceAndEndTheirRunWithIt() {
        var config = spy(new ApiTestAgentConfig(environment(Map.of())));
        when(config.getActionRetryPolicy()).thenReturn(new RetryPolicy(2, 0, 10_000));
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(any(), any(), any())).thenReturn(new GenAiModel(model));
        var factory = new ApiAgentsBeanFactory(modelFactory, config, new BudgetManager(config));
        var stepAgent = factory.testStepAgent(mock(ApiRequestTools.class), mock(ApiAssertionTools.class), mock(TestContextDataTools.class));
        var preconditionAgent = factory.preconditionAgent(mock(ApiRequestTools.class), mock(ApiAssertionTools.class),
                mock(TestContextDataTools.class));

        assertThatThrownBy(() -> stepAgent.executeAndGetResult(() -> stepAgent.execute(List.of(TextContent.from("GET /orders")))))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("the target system is not configured");
        assertThatThrownBy(() -> preconditionAgent.executeAndGetResult(
                () -> preconditionAgent.execute(List.of(TextContent.from("An order exists")))))
                .isInstanceOf(AgentInterruptedException.class)
                .hasMessageContaining("the target system is not configured");
        assertThat(model.requests()).hasSize(2).allSatisfy(request -> assertThat(request.toolSpecifications())
                .extracting(ToolSpecification::name).containsOnlyOnce("interruptExecution"));
    }
}
