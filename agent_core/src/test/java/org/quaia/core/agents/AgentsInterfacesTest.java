// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.agents;

import dev.langchain4j.service.Result;
import org.junit.jupiter.api.Test;
import org.quaia.core.dto.FinalResult;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentsInterfacesTest {

    void genericAiAgentDefaultMethods() {
        GenericAiAgent<TestFinalResult> agent = new GenericAiAgent<>() {
            public String getAgentTaskDescription() {
                return "test task";
            }
        };

        TestFinalResult payload = new TestFinalResult("test");
        var successResult = agent.createSuccessResult(payload);
        assertThat(successResult.isSuccess()).isTrue();
        assertThat(successResult.getResultPayload()).isEqualTo(payload);

        var errorResult = agent.createErrorResult(org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR, "error", payload);
        assertThat(errorResult.isSuccess()).isFalse();
        assertThat(errorResult.getMessage()).isEqualTo("error");
        assertThat(errorResult.getResultPayload()).isEqualTo(payload);

        Result<Object> resultWrapper = mock(Result.class);
        when(resultWrapper.content()).thenReturn(payload);
        assertThat(agent.extractResult(resultWrapper)).isEqualTo(payload);

        when(resultWrapper.content()).thenReturn(null);
        dev.langchain4j.service.tool.ToolExecution toolExecution = mock(dev.langchain4j.service.tool.ToolExecution.class);
        when(toolExecution.resultObject()).thenReturn(payload);
        when(resultWrapper.toolExecutions()).thenReturn(List.of(toolExecution));
        assertThat(agent.extractResult(resultWrapper)).isEqualTo(payload);
    }

    private record TestFinalResult(String value) implements FinalResult {
    }
}
