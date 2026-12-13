// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.quaia.core.model.ModelFactory.ModelAddress;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BaseUiAgent.VisionBasedAgent;
import org.quaia.dto.AspectVerificationResult;
import org.quaia.model.ImageContentCreator;

import java.util.List;

/**
 * Agent responsible for verifying test step expected results for UI tests.
 * It uses tools to perform the actual verification.
 */
public interface UiTestStepVerificationAgent extends BaseUiAgent<AspectVerificationResult>, VisionBasedAgent {
    @Override
    default String getAgentTaskDescription() {
        return "Verifying test step actual results";
    }

    Result<String> verify(
            @UserMessage List<Content> userMessage,
            @UserMessage List<Content> screenshotsWithLabels);

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return new ImageContentCreator(config.getTestStepVerificationAgentImageDetailLevel(),
                ModelAddress.parse(config.getTestStepVerificationAgentModel()).route(), config.getMaxModelImagePixels());
    }
}
