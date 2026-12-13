// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.quaia.core.model.ModelFactory.ModelAddress;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BaseUiAgent.VisionBasedAgent;
import org.quaia.core.dto.EmptyExecutionResult;
import org.quaia.model.ImageContentCreator;

import java.util.List;

/**
 * Agent responsible for executing test case preconditions.
 */
public interface UiPreconditionActionAgent extends BaseUiAgent<EmptyExecutionResult>, VisionBasedAgent {
    Result<String> execute(
            @UserMessage List<Content> userMessage,
            @UserMessage ImageContent screenshot);

    @Override
    default String getAgentTaskDescription() {
        return "Executing precondition action related to UI";
    }

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getPreconditionActionAgentImageDetailLevel(),
                ModelAddress.parse(config.getPreconditionActionAgentModel()).route(), config.getMaxModelImagePixels());
    }
}
