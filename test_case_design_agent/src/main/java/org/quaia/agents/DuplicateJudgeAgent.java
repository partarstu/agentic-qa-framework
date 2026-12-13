// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.agents.DuplicateJudgeAgent.TestCaseDuplicateJudgement;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** Judges which saved test cases of the project overlap in coverage with a test case of a design. */
public interface DuplicateJudgeAgent extends GenericAiAgent<TestCaseDuplicateJudgement> {

    Result<String> judge(@UserMessage List<Content> testCaseAndCandidates);

    @Override
    default String getAgentTaskDescription() {
        return "judging the duplicate candidates of a test case";
    }

    @Description("The duplicate judge's verdict over the duplicate candidates of one reviewed test case")
    record TestCaseDuplicateJudgement(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("Only the candidates which genuinely overlap in coverage with the reviewed test case; empty when none of them "
                    + "does")
            @NotNull List<OverlappingTestCase> overlappingTestCases) implements FinalResult {

        public TestCaseDuplicateJudgement {
            overlappingTestCases = List.copyOf(requireNonNullElse(overlappingTestCases, List.of()));
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static TestCaseDuplicateJudgement endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) TestCaseDuplicateJudgement result) {
            return result;
        }
    }

    @Description("An existing test case whose coverage overlaps the reviewed one")
    record OverlappingTestCase(
            @Description("The key of the candidate test case which overlaps in coverage")
            @NotNull String testCaseKey,
            @Description("What exactly both test cases cover in common")
            @NotNull String overlapExplanation,
            @Description("Whether the candidate verifies everything the reviewed test case verifies, so that the reviewed one adds no "
                    + "coverage of its own")
            boolean fullyCovers) {
    }
}
