// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.quaia.core.model.ModelFactory.ModelAddress;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BaseUiAgent.VisionBasedAgent;
import org.quaia.agents.KnowledgeSuggestionAgent.KnowledgeSuggestionResult;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.model.ImageContentCreator;

import java.util.List;
import com.fasterxml.jackson.annotation.JsonFormat;

import static com.fasterxml.jackson.annotation.JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY;
import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

/**
 * AI agent that suggests preconditions, effects, and child steps for new procedures whose knowledge is being collected.
 */
public interface KnowledgeSuggestionAgent extends GenericAiAgent<KnowledgeSuggestionResult>, VisionBasedAgent {
    Result<String> suggest(@UserMessage List<Content> userMessage, @UserMessage ImageContent screenshot);

    @Override
    default String getAgentTaskDescription() {
        return "Suggesting information about the procedure (decomposition, effects/preconditions, test data etc.)";
    }

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getKnowledgeSuggestionAgentImageDetailLevel(),
                ModelAddress.parse(config.getKnowledgeSuggestionAgentModel()).route(), config.getMaxModelImagePixels());
    }

    /**
     * AI suggestions the procedure editor pre-populates a new procedure with, where {@code isAtomicSuggestion} marks a
     * procedure the AI deems indecomposable. Test data is excluded because it comes from the test step at execution time.
     */
    @Description("AI-suggested preconditions, effects, negated effects, expected results, and child steps for a new procedure")
    record KnowledgeSuggestionResult(
            @Description("List of suggested precondition phrases that must be true before this procedure can execute")
            List<String> suggestedPreconditions,
            @Description("List of suggested effect phrases that will be true after this procedure executes successfully")
            List<String> suggestedEffects,
            @Description("List of suggested negated-effect phrases: states that were true before this procedure executes and stop being "
                    + "true after it executes successfully, phrased like effects")
            List<String> suggestedNegatedEffects,
            @JsonFormat(with = ACCEPT_SINGLE_VALUE_AS_ARRAY)
            @Description("List of suggested expected-result descriptions after execution")
            @NotNull List<String> suggestedExpectedResults,
            @Description("List of suggested child steps if this should be a composite procedure")
            List<SuggestedStep> suggestedChildSteps,
            @Description("True if this should be an atomic (indecomposable) step, false if it should be composite")
            boolean isAtomicSuggestion
    ) implements FinalResult {

        /**
         * Represents a suggested child step within a composite procedure.
         * Atomicity and expected results are determined when the user edits the child step.
         *
         * @param description the suggested description of what the child step does
         */
        @Description("A suggested child step within a composite procedure")
        public record SuggestedStep(
                @Description("The suggested description of what the child step does")
                String description
        ) {
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static KnowledgeSuggestionResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) KnowledgeSuggestionResult result) {
            return result;
        }

        public @NotNull String suggestedExpectedResultsText() {
            return suggestedExpectedResults == null ? "" : String.join(System.lineSeparator(), suggestedExpectedResults);
        }

        public static KnowledgeSuggestionResult empty() {
            return new KnowledgeSuggestionResult(List.of(), List.of(), List.of(), List.of(), List.of(), true);
        }
    }
}
