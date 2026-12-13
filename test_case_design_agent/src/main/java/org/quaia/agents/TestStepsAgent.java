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
import org.quaia.agents.TestStepsAgent.TestStepSequences;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.TestCase.TestStep;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNull;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** Generates the test step sequences of a story's acceptance criteria, or of the test cases a review found missing. */
public interface TestStepsAgent extends GenericAiAgent<TestStepSequences> {

    Result<String> generate(@UserMessage List<Content> storyContextAndRequest);

    @Override
    default String getAgentTaskDescription() {
        return "generating the test steps of a Jira story";
    }

    @Description("The test step sequences generated for the acceptance criteria items or for the missing test cases")
    record TestStepSequences(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("List of test step sequences for multiple acceptance criteria")
            @NotNull List<TestStepSequence> sequences) implements FinalResult {

        public TestStepSequences {
            sequences = List.copyOf(requireNonNull(sequences, "sequences is required"));
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static TestStepSequences endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) TestStepSequences result) {
            return result;
        }
    }

    @Description("The test steps which cover one acceptance criteria item")
    record TestStepSequence(
            @Description("The ID of the acceptance criteria item which these steps cover")
            @NotNull String acceptanceCriterionId,
            @Description("List of test steps ordered in the logical execution sequence")
            @NotNull List<TestStep> steps) {

        public TestStepSequence {
            steps = List.copyOf(requireNonNull(steps, "steps is required"));
        }
    }
}
