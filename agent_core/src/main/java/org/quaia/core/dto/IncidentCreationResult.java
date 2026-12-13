// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.output.structured.Description;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

@Description("the result of the incident creation")
public record IncidentCreationResult(
        @JsonProperty(required = false)
        @Description(LLM_COMMENTS_DESCRIPTION)
        @Nullable String llmComments,
        @JsonProperty(required = false)
        @Description("the numeric issue ID of the created incident")
        @Nullable Long incidentId,
        @Description("the key of the created incident, null if duplicates are detected")
        @Nullable String incidentKey,
        @Description("all identified duplicate incidents, may be empty")
        @NotNull List<DuplicateIssue> duplicates) implements FinalResult {

    public IncidentCreationResult {
        duplicates = duplicates == null ? List.of() : List.copyOf(duplicates);
    }

    @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
    public static IncidentCreationResult endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) IncidentCreationResult result) {
        return result;
    }

    @Description("an existing incident Jira issue which is a candidate for being a duplicate of the current incident")
    public record DuplicateIssue(
            @Description("the numeric issue ID of the existing incident Jira issue")
            String issueId,
            @Description("the key of the existing incident Jira issue")
            String issueKey,
            @Description("elaborate justification of the decision about being or not being a duplicate")
            String message) {
    }
}
