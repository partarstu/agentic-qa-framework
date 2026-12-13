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

import java.util.List;
import org.quaia.agents.UiElementDescriptionExtractionAgent.UiElementDescriptionResult;
import org.quaia.core.dto.FinalResult;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

/**
 * AI agent that extracts the UI element description from a test action description.
 */
public interface UiElementDescriptionExtractionAgent extends BaseUiAgent<UiElementDescriptionResult> {
    Result<String> extract(@UserMessage List<Content> procedureDescription);

    @Override
    default String getAgentTaskDescription() {
        return "Extracting UI element description from procedure description";
    }

    /**
     * Result from the UI element description extraction agent.
     */
    @Description("Extracted UI element description from a procedure description")
    record UiElementDescriptionResult(
            @Description("The UI element description extracted from the procedure description")
            String elementDescription
    ) implements FinalResult {

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static UiElementDescriptionResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) UiElementDescriptionResult result) {
            return result;
        }

        public static UiElementDescriptionResult empty() {
            return new UiElementDescriptionResult("");
        }
    }
}
