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
import org.quaia.agents.DbUiElementSelectionAgent.DbUiElementSelectionResult;
import org.quaia.core.dto.FinalResult;
import org.quaia.model.ImageContentCreator;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

/**
 * Agent responsible for selecting the best matching UI element from a list of candidates
 * retrieved from the database, based on the current screenshot of the screen.
 */
public interface DbUiElementSelectionAgent extends BaseUiAgent<DbUiElementSelectionResult>, VisionBasedAgent {
    Result<String> selectBestElementFromCandidates(@UserMessage List<Content> candidatesInfo,
                                                   @UserMessage ImageContent screenshot);

    @Override
    default String getAgentTaskDescription() {
        return "Selecting the best matching to the description UI element based on the screenshot and existing elements in knowledge graph";
    }

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getDbElementCandidateSelectionAgentImageDetailLevel(),
                ModelAddress.parse(config.getDbElementCandidateSelectionAgentModel()).route(), config.getMaxModelImagePixels());
    }

    /**
     * Represents the result of selecting the best matching UI element from a list of candidates.
     */
    @Description("The result of selecting the best matching UI element from a list of candidates based on the screenshot")
    record DbUiElementSelectionResult(
            @Description("Flag which defines if the target element was actually found on the screenshot based on its description.")
            boolean targetElementIdentified,
            @Description("Indicates whether a matching element was found. Must be \"false\" if none of the " +
                    "candidate elements match what is visible on the screenshot, \"true\" otherwise.")
            boolean atLeastOneCandidateMatches,
            @Description("contains the unique ID of the selected element candidate. If the value of \"atLeastOneCandidateMatches\" field " +
                    "is \"false\", this field must be an empty string, \"\".")
            String selectedElementId,
            @Description("contains comments explaining the selection decision. If \"atLeastOneCandidateMatches\" is \"true\", explain " +
                    "why this element was selected over others, focusing on matching candidate's info and visual " +
                    "characteristics. If \"atLeastOneCandidateMatches\" is \"false\", explain why none of the candidates matched.")
            String message) implements FinalResult {
        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static DbUiElementSelectionResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) DbUiElementSelectionResult result) {
            return result;
        }
    }
}
