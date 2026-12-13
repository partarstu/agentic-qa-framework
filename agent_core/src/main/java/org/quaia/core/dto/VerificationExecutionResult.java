// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;


@Description("the result of the verification")
public record VerificationExecutionResult (
        @Description("indicates whether the verification succeeded (true) or failed (false).")
        boolean success,
        @Description("contains a detailed description of the failure, if the verification failed. If the verification " +
                "succeeded, this field must contain the justification of the positive verification result, i.e. the explicit " +
                "description of the actual state and why this state means that the verification result is successful.")
        String message) implements FinalResult {
    @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
    public static VerificationExecutionResult endExecutionAndGetFinalResult(
            @P(FINAL_RESULT_PARAM_DESCRIPTION) VerificationExecutionResult result) {
        return result;
    }
}