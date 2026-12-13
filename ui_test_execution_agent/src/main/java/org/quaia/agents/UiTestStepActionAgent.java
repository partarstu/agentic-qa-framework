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
 * Agent responsible for executing UI actions (test step actions or precondition actions).
 */
public interface UiTestStepActionAgent extends BaseUiAgent<EmptyExecutionResult>, VisionBasedAgent {
    @Override
    default String getAgentTaskDescription() {
        return "Executing action";
    }

    Result<String> execute(
            @UserMessage List<Content> userMessage,
            @UserMessage ImageContent screenshot);

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getTestStepActionAgentImageDetailLevel(),
                ModelAddress.parse(config.getTestStepActionAgentModel()).route(), config.getMaxModelImagePixels());
    }
}
