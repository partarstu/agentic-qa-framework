// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.orchestrator.agents.MultiRoutingAgent.SelectedAgents;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;

/** Selects every registered agent that can execute a task. */
public interface MultiRoutingAgent extends GenericAiAgent<SelectedAgents> {
    Result<String> selectAgents(@UserMessage List<Content> routingRequest);

    @Override
    default String getAgentTaskDescription() {
        return "selecting every registered agent suitable for a task";
    }

    @Description("Every agent that is suitable for the task")
    record SelectedAgents(
            @Description("The IDs of all agents that are suitable for the task execution")
            @NotNull List<String> ids,
            @JsonProperty(required = false)
            @Description("Justification of the selection, to be given whenever the selected set is empty or partial")
            @Nullable String justification) implements FinalResult {

        public SelectedAgents {
            ids = List.copyOf(requireNonNull(ids, "ids is required"));
            justification = requireNonNullElse(justification, "");
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static SelectedAgents endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) SelectedAgents result) {
            return result;
        }
    }
}
