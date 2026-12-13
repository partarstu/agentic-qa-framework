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
import org.jetbrains.annotations.Nullable;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNull;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** Reviews the requirements of a Jira issue, comments the feedback on the issue and returns it. */
public interface RequirementsReviewAgent extends GenericAiAgent<RequirementsReviewAgent.RequirementsReviewFeedback> {

    Result<String> reviewRequirements(@UserMessage List<Content> reviewRequest);

    @Override
    default String getAgentTaskDescription() {
        return "reviewing the requirements of a Jira issue";
    }

    @Description("the feedback of the requirements review")
    record RequirementsReviewFeedback(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("the review comment posted on the Jira issue, exactly as the review tool returned it")
            @NotNull String suggestedImprovements) implements FinalResult {

        public RequirementsReviewFeedback {
            requireNonNull(suggestedImprovements, "suggestedImprovements is required");
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static RequirementsReviewFeedback endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) RequirementsReviewFeedback result) {
            return result;
        }
    }
}
