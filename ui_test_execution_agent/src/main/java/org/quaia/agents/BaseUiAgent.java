// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.dto.OperationExecutionResult.ExecutionStatus;
import org.quaia.core.dto.FinalResult;
import org.quaia.model.ImageContentCreator;
import org.quaia.utils.UiCommonUtils;

import java.awt.image.BufferedImage;
import java.util.Objects;
import dev.langchain4j.model.output.structured.Description;

import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;

public interface BaseUiAgent<T extends FinalResult> extends GenericAiAgent<T> {
    Logger LOG = LoggerFactory.getLogger(BaseUiAgent.class);

    default BufferedImage captureErrorScreenshot() {
        return UiCommonUtils.captureScreen();
    }

    @Override
    default UiOperationExecutionResult<T> createSuccessResult(T result) {
        return new UiOperationExecutionResult<>(SUCCESS, "Execution successful", result, null);
    }

    @Override
    default OperationExecutionResult<T> createErrorResult(ExecutionStatus status, String message, T result) {
        return new UiOperationExecutionResult<>(status, message, result, captureErrorScreenshot());
    }

    /**
     * Implemented by every agent which is sent a screenshot. The agent itself states which of the configured image settings are
     * its own, so that a caller holding the agent never has to know which settings belong to it.
     */
    interface VisionBasedAgent {

        /**
         * How this agent's screenshots are encoded for its model, according to the agent's configured image detail level and model
         * provider.
         */
        @NotNull
        ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config);
    }

    @Description("Result of a tool execution containing status, message, optional screenshot, typed payload, and timestamp")
    final class UiOperationExecutionResult<T> extends OperationExecutionResult<T> {
        private final @Nullable BufferedImage screenshot;

        public UiOperationExecutionResult(ExecutionStatus executionStatus, String message, @Nullable T resultPayload,
                                          @Nullable BufferedImage screenshot) {
            super(executionStatus, message, resultPayload);
            this.screenshot = screenshot;
        }

        public @Nullable BufferedImage screenshot() {
            return screenshot;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof UiOperationExecutionResult<?> that)) {
                return false;
            }
            if (!super.equals(o)) {
                return false;
            }

            return Objects.equals(screenshot, that.screenshot);
        }

        @Override
        public int hashCode() {
            int result = super.hashCode();
            result = 31 * result + Objects.hashCode(screenshot);
            return result;
        }
    }
}