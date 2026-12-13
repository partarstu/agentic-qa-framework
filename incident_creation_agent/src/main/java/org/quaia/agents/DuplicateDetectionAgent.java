// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

/** Decides which of the already reported incidents describe the same underlying issue as a new one. */
public interface DuplicateDetectionAgent extends GenericAiAgent<DuplicateDetectionAgent.DuplicateDetectionResult> {

    Result<String> detectDuplicates(@UserMessage List<Content> incidentAndCandidates);

    @Override
    default String getAgentTaskDescription() {
        return "checking which reported incidents duplicate the new one";
    }

    @Description("the result of the duplicate detection for the current incident")
    record DuplicateDetectionResult(
            @JsonProperty(required = false)
            @Description("only the candidates confirmed to be actual duplicates of the current incident")
            @NotNull List<DuplicateIssue> duplicates,
            @JsonProperty(required = false)
            @Description("summary of the duplicate detection outcome")
            @NotNull String message) implements FinalResult {

        public DuplicateDetectionResult {
            duplicates = duplicates == null ? List.of() : List.copyOf(duplicates);
            message = message == null ? "" : message;
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static DuplicateDetectionResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) DuplicateDetectionResult result) {
            return result;
        }
    }
}
