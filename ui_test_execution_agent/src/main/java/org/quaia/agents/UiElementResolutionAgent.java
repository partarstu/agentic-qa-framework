// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import org.quaia.agents.UiElementResolutionAgent.UiElementLocationResult;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.utils.NormalizedCoordinates.ScreenRegion;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

/**
 * One-shot sub-agent that resolves a UI element for an atomic knowledge-collecting procedure, locating it and creating it in the
 * DB if needed. It ends through {@link UiElementLocationResult#endExecutionAndGetFinalResult}, which returns the resolved
 * element's alias, name and bounding box.
 */
public interface UiElementResolutionAgent extends GenericAiAgent<UiElementLocationResult> {
    String DESCRIPTION_EXTRACTION_WORKFLOW_PART =
            "Extract the UI element description from the provided action description. If any relevant for the element data is provided, " +
                    "never include it in the element description - this data must be provided as a separate argument to each tool " +
                    "which requires it.";
    String CREATE_UI_ELEMENT_IN_DB_WORKFLOW_PART = """
            a. Show the spinner with the message "Creating element in DB...".
            b. Create the element in the database using the corresponding tool, passing the extracted element description and any provided to you relevant element data.
            c. Hide the spinner.
            d. If creation in DB failed, end execution immediately and return a failure result with info that the element was not found in DB.""";
    String VISUAL_GROUNDING_WORKFLOW_PART = """
            a. Show the spinner with the message "Locating UI element on the screen...".
            b. Locate the (found or created in DB) UI element on the screen based on its ID using the corresponding tool, passing any provided to you relevant element data.
            c. Hide the spinner.
            b. Return the final result. If the element was not located successfully, always provide a short and user-friendly explanation of why it happened.""";

    String RESOLVE_WORKFLOW = """
            1. %s
            2. Show the spinner with the message "Searching for element in DB..." using the spinner tool.
            3. Search for the element in the database using the corresponding tool with the extracted element description.
            4. If the element was not found in the database, do the following:
               %s
            5. Do the following:
               %s
            """.formatted(DESCRIPTION_EXTRACTION_WORKFLOW_PART, CREATE_UI_ELEMENT_IN_DB_WORKFLOW_PART, VISUAL_GROUNDING_WORKFLOW_PART);

    String CREATE_WORKFLOW = """
            1. %s
            2. Do the following:
               %s
            """.formatted(CREATE_UI_ELEMENT_IN_DB_WORKFLOW_PART, VISUAL_GROUNDING_WORKFLOW_PART);

    Result<String> resolveForAction(
            @UserMessage List<Content> userMessage,
            // This one is a placeholder in the system prompt
            @V("execution_workflow") String executionWorkflow);

    @Override
    default String getAgentTaskDescription() {
        return "Resolves UI element for specific test action";
    }

    /**
     * Final result DTO for locating an element on the screen or creating it in DB.
     */
    @Description("The result of UI element location or creation during a collecting knowledge procedure resolution.")
    record UiElementLocationResult(
            @Description("Whether the element was successfully located or created.")
            boolean success,
            @Description("The short alias of the located or created UI element. Empty if the operation was not successful.")
            String elementId,
            @Description("The name of the located or created UI element. Empty if the operation was not successful.")
            String elementName,
            @Description("The screen region of the located element, normalized to [0, 1000], exactly as returned by the UI element " +
                    "location tool. Null if the operation was not successful.")
            ScreenRegion elementScreenRegion,
            @Description("A short, user-friendly message explaining the result, especially in case of failure.") String message
    )
            implements FinalResult {

        public static UiElementLocationResult empty() {
            return new UiElementLocationResult(false, null, null, null, null);
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static UiElementLocationResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) UiElementLocationResult result) {
            return result;
        }
    }
}
