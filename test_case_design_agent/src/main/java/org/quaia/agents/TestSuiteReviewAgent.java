// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.agents.TestSuiteReviewAgent.TestSuiteReview;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.dto.ReviewFinding;

import java.util.List;

import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** Reviews the whole set of test cases of a design for coverage gaps and duplicate coverage. */
public interface TestSuiteReviewAgent extends GenericAiAgent<TestSuiteReview> {

    Result<String> review(@UserMessage List<Content> storyContextAndTestCases);

    @Override
    default String getAgentTaskDescription() {
        return "reviewing the whole set of test cases";
    }

    @Description("The review of the whole set of test cases of a design")
    record TestSuiteReview(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("The findings about the test cases as a whole set, empty when there are none")
            @NotNull List<ReviewFinding> findings) implements FinalResult {

        public TestSuiteReview {
            findings = List.copyOf(requireNonNullElse(findings, List.of()));
        }
    }
}
