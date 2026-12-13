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
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriteria;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;

import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNull;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;

/** Derives the acceptance criteria of a Jira story from its content and attachments. */
public interface AcceptanceCriteriaAgent extends GenericAiAgent<AcceptanceCriteria> {

    Result<String> extract(@UserMessage List<Content> storyAndAttachments);

    @Override
    default String getAgentTaskDescription() {
        return "extracting the acceptance criteria of a Jira story";
    }

    @Description("The acceptance criteria derived from the Jira issue")
    record AcceptanceCriteria(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("List of extracted acceptance criteria")
            @NotNull List<AcceptanceCriterion> items,
            @Description("Whether the acceptance criteria were derived because the Jira issue has no acceptance criteria list: true for "
                    + "derived criteria, false for the items of its acceptance criteria list")
            boolean derived) implements FinalResult {
        private static final String ID_FORMAT = "AC-%d";

        public AcceptanceCriteria {
            items = List.copyOf(requireNonNull(items, "items is required"));
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static AcceptanceCriteria endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) AcceptanceCriteria result) {
            result.numberingError().ifPresent(error -> {
                throw retryable(error);
            });
            return result;
        }

        /** The reason to answer again when the criteria are not numbered AC-1, AC-2 and so on in their order. */
        @NotNull Optional<String> numberingError() {
            var ids = items.stream().map(AcceptanceCriterion::id).toList();
            var expectedIds = IntStream.rangeClosed(1, items.size()).mapToObj(ID_FORMAT::formatted).toList();
            if (ids.equals(expectedIds)) {
                return Optional.empty();
            }
            return Optional.of("The acceptance criteria must have the IDs %s in this order, each the position of the criterion, but have %s."
                    .formatted(expectedIds, ids));
        }
    }

    @Description("An acceptance criterion of the Jira issue, with the further issue information relevant to it")
    record AcceptanceCriterion(
            @Description("The ID of the acceptance criterion (e.g., 'AC-1')")
            @NotNull String id,
            @Description("The text of the acceptance criterion")
            @NotNull String text,
            @Description("All information from the Jira issue content, beyond the criterion's own text, which is relevant to this "
                    + "acceptance criteria item")
            @NotNull String additionalInfo) {
    }
}
