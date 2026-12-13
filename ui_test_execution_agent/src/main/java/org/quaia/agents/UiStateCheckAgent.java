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
import org.quaia.agents.UiStateCheckAgent.UiStateCheckResult;
import org.quaia.core.dto.FinalResult;
import org.quaia.model.ImageContentCreator;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

public interface UiStateCheckAgent extends BaseUiAgent<UiStateCheckResult>, VisionBasedAgent {
    Result<String> check(@UserMessage List<Content> userMessage, @UserMessage ImageContent screenshot);

    @Override
    default String getAgentTaskDescription() {
        return "Checking UI state";
    }

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getUiStateCheckAgentImageDetailLevel(),
                ModelAddress.parse(config.getUiStateCheckAgentModel()).route(), config.getMaxModelImagePixels());
    }

    @Description("the result of UI expected vs. actual state comparison")
    record UiStateCheckResult(
            @Description("indicates whether the expected and actual states match.")
            boolean success,
            @Description("contains a detailed justification of the match or mismatch.")
            String message) implements FinalResult {
        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static UiStateCheckResult endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) UiStateCheckResult result) {
            return result;
        }
    }
}
