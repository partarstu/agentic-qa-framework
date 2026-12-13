// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.jetbrains.annotations.Nullable;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;

@Description("Result of executing any action which doesn't expect the return value")
public record EmptyExecutionResult(
        @Description("Indicates whether the execution was successful (true) or failed (false).")
        boolean executionSuccess,
        @Description("A message describing the failure or error, if any. " +
                "Required only when execution failed — must explain the root cause of the failure or error.")
        @Nullable String message)
        implements FinalResult {
    @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
    public static EmptyExecutionResult endExecutionAndGetFinalResult(
            @P(FINAL_RESULT_PARAM_DESCRIPTION) EmptyExecutionResult result) {
        return result;
    }
}