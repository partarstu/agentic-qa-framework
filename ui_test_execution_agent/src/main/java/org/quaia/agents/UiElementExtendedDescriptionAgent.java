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
import org.quaia.agents.UiElementExtendedDescriptionAgent.UiElementIdentificationResult;
import org.quaia.core.dto.FinalResult;
import org.quaia.model.ImageContentCreator;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

public interface UiElementExtendedDescriptionAgent extends BaseUiAgent<UiElementIdentificationResult>, VisionBasedAgent {
    Result<String> describeUiElement(@UserMessage List<Content> userMessage, @UserMessage ImageContent screenshot);

    @Override
    default String getAgentTaskDescription() {
        return "Describing the UI element based on description";
    }

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getUiElementDescriptionMatcherAgentImageDetailLevel(),
                ModelAddress.parse(config.getUiElementDescriptionMatcherAgentModel()).route(), config.getMaxModelImagePixels());
    }

    @Description("The result of target element identification.")
    record UiElementIdentificationResult(
            @Description("Flag which defines if the target UI element was actually located on the screenshot.")
            boolean targetElementIdentified,
            @Description("Flag which defines if multiple instances of the target UI element were found on the screenshot.")
            boolean multipleElementsIdentified,
            @Description(value = "Extracted information about the located UI element. Must be null, if the target UI element was not " +
                    "found on the screenshot or if multiple instances of the target UI element were found.")
            UiElementDescription elementDescription)
            implements FinalResult {

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static UiElementIdentificationResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) UiElementIdentificationResult result) {
            return result;
        }
    }

    @Description("the extracted by you information about the target UI element")
    record UiElementDescription(
            @Description("Name of the target element derived from its original description.")
            String name,
            @Description("An accurate, specific, compact information about the visual appearance of the target element. " +
                    "This information must be enough for you to find this element on the screenshot, but at the same time this info " +
                    "shouldn't contain any details which are too specific and might change over time (e.g. color, size etc.)")
            String ownDescription,
            @Description("The detailed description of the location of the target element relative to the nearest neighboring " +
                    "element or elements. This information must be enough for you to find this element on the screenshot if multiple " +
                    "similar elements are displayed on it, e.g. in case of multiple identical check-boxes or input fields with unique " +
                    "labels, multiple identical buttons related to different forms or dialogs etc. This info shouldn't contain any " +
                    "details which are too specific and might easily change over time during refactoring of UI.")
            String locationDescription,
            @Description("Name or very short description of the direct parent (enclosing) element (e.g. page/form/dialog/popup/view " +
                    "etc.) in which the target element is located.")
            String parentSummary,
            @Description("Flag which defines if the target element depends on the data (if its content is dynamic). Examples of " +
                    "data-dependent elements are: any option in the dropdown list, calendar day icon in the calendar grid, check-box " +
                    "with dynamic label etc.")
            boolean elementIsDataDependent) {
    }
}
