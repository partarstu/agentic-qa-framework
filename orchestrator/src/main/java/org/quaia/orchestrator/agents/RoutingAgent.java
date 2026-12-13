// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNull;

/** Decides which registered agent executes a task. */
public interface RoutingAgent extends GenericAiAgent<RoutingDecision> {
    Result<String> route(@UserMessage List<Content> routingRequest);

    @Override
    default String getAgentTaskDescription() {
        return "routing a task to a registered agent";
    }

    /** The routing model's decision on one task, each kind returned by a result tool of its own. */
    sealed interface RoutingDecision extends FinalResult {
        String JUSTIFICATION_DESCRIPTION = "Elaborate justification of the decision";

        @NotNull String justification();

        @Tool(value = "Returns the decision that the selected registered agent, which is currently available, executes the task.",
                returnBehavior = IMMEDIATE_IF_LAST)
        static AgentSelected selectAgent(@P("The selected agent and the justification of the decision") AgentSelected decision) {
            return decision;
        }

        @Tool(value = "Returns the decision that a registered agent could execute the task, but none of the suitable agents is currently "
                + "available.", returnBehavior = IMMEDIATE_IF_LAST)
        static SuitableAgentBusy reportSuitableAgentBusy(@P("The justification of the decision") SuitableAgentBusy decision) {
            return decision;
        }

        @Tool(value = "Returns the decision that no registered agent can execute the task, whatever its availability.",
                returnBehavior = IMMEDIATE_IF_LAST)
        static NoSuitableAgent reportNoSuitableAgent(@P("The justification of the decision") NoSuitableAgent decision) {
            return decision;
        }

        @Description("A suitable agent is registered and currently available")
        record AgentSelected(
                @Description("ID of the single most suitable agent, taken from the registry list")
                @NotNull String agentId,
                @Description(JUSTIFICATION_DESCRIPTION)
                @NotNull String justification) implements RoutingDecision {

            public AgentSelected {
                requireNonNull(agentId, "agentId is required");
                requireNonNull(justification, "justification is required");
            }
        }

        @Description("A suitable agent is registered, but none of the suitable agents is available right now")
        record SuitableAgentBusy(
                @Description(JUSTIFICATION_DESCRIPTION)
                @NotNull String justification) implements RoutingDecision {

            public SuitableAgentBusy {
                requireNonNull(justification, "justification is required");
            }
        }

        @Description("No registered agent can execute the task, whatever its availability")
        record NoSuitableAgent(
                @Description(JUSTIFICATION_DESCRIPTION)
                @NotNull String justification) implements RoutingDecision {

            public NoSuitableAgent {
                requireNonNull(justification, "justification is required");
            }
        }
    }
}
