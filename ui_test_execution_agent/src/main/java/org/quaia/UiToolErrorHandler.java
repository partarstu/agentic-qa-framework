// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import dev.langchain4j.service.tool.ToolErrorContext;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.tools.ElementLocatorTools.ElementLocationException;
import org.quaia.tools.ElementLocatorTools.ElementLocationException.ElementLocationStatus;

import java.util.List;


import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.*;

public class UiToolErrorHandler extends DefaultToolErrorHandler {
    private static final List<ErrorCategory> terminalErrors = List.of(NON_RETRYABLE_ERROR, TIMEOUT,
            TERMINATION_BY_USER);

    private final UiTestAgentConfig config;

    public UiToolErrorHandler(RetryPolicy retryPolicy, UiTestAgentConfig config) {
        super(retryPolicy, config.isFullyUnattended());
        this.config = config;
    }

    @Override
    protected List<ErrorCategory> getTerminalErrors() {
        return terminalErrors;
    }

    @Override
    public ToolErrorHandlerResult handle(Throwable error, ToolErrorContext context) {
        switch (error) {
            case ElementLocationException locationException -> {
                // An invented or mistyped ID is a mistake the model corrects itself, so it goes back to the model in both modes;
                // the retry policy bounds it so a model which keeps guessing still ends on the terminal path.
                if (locationException.getStatus() == ElementLocationStatus.UNKNOWN_ELEMENT_ID) {
                    return handleRetryableToolError(context, locationException.getMessage(), true);
                }
                // In SUPERVISED mode, all other element location failures are terminal — propagate
                // to executeAtomicStep for HITL retry.
                if (config.isSupervised()) {
                    throw locationException;
                }
                // In UNATTENDED mode, only visual grounding failures are retryable (agent can
                // retry locating on screen). DB-level failures and unknown errors are terminal.
                return switch (locationException.getStatus()) {
                    case ELEMENT_NOT_FOUND_ON_SCREEN_VISUAL_AND_ALGORITHMIC_FAILED,
                            ELEMENT_NOT_FOUND_ON_SCREEN_VALIDATION_FAILED ->
                        handleRetryableToolError(context, locationException.getMessage());
                    default -> throw locationException;
                };
            }
            case ToolExecutionException toolExecutionException -> {
                if (config.isSupervised() || getTerminalErrors().contains(toolExecutionException.getErrorCategory())) {
                    throw toolExecutionException;
                } else {
                    return handleRetryableToolError(context, toolExecutionException.getMessage());
                }
            }
            case null, default -> throw unhandledError(error);
        }
    }
}
