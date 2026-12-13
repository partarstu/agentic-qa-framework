// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

public interface FinalResult {
    String TOOL_DESCRIPTION = "Ends the execution and returns the final result, if any.";
    String FINAL_RESULT_PARAM_DESCRIPTION = "The final result of the execution";
    String LLM_COMMENTS_DESCRIPTION = "debug comments regarding any exceptional situations, missing tools, information gaps, or other "
            + "issues encountered during task execution; explains what prevented full task completion or gives additional context about "
            + "the result";
}