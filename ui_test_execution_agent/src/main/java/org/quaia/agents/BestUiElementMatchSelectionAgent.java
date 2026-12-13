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
import dev.langchain4j.service.V;
import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BaseUiAgent.VisionBasedAgent;
import org.quaia.agents.BestUiElementMatchSelectionAgent.BestUiElementVisualMatchResult;
import org.quaia.core.dto.FinalResult;
import org.quaia.model.ImageContentCreator;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

public interface BestUiElementMatchSelectionAgent extends BaseUiAgent<BestUiElementVisualMatchResult>, VisionBasedAgent {
    Result<String> selectBestElement(
            @UserMessage List<Content> prompt,
            @UserMessage ImageContent screenshot,
            @V("bounding_box_color") String boundingBoxColor);

    @Override
    default String getAgentTaskDescription() {
        return "Selecting the best matching to the description UI element based on the screenshot and found bounding boxes";
    }

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getUiElementVisualMatchAgentImageDetailLevel(),
                ModelAddress.parse(config.getUiElementVisualMatchAgentModel()).route(), config.getMaxModelImagePixels());
    }

    @Description("the identified best match of the bounding box for a target UI element")
    record BestUiElementVisualMatchResult(
            @Description("indicates whether there is a match. Must be \"false\", if you're sure that there are" +
                    " no bounding boxes which correctly mark the target UI element based on its info and visual characteristics," +
                    " \"true\" otherwise.")
            boolean success,
            @Description("contains the ID of the identified bounding box. If the value of \"success\" field " +
                    "is \"false\", this field must be an empty string, \"\".")
            String boundingBoxId,
            @Description("contains any comments regarding the results of identification. If the value of \"success\" field is " +
                    "\"true\", this field should have your comments clarifying why a specific bounding box was identified comparing to " +
                    "others. If the value of \"success\" field is \"false\", this field should have your comments " +
                    "clarifying why you found no good match at all.")
            String message) implements FinalResult {

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static BestUiElementVisualMatchResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) BestUiElementVisualMatchResult result) {
            return result;
        }
    }
}
