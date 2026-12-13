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
import org.quaia.agents.TestCaseReviewAgent.TestCaseReviewFeedback;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.dto.ReviewFinding;

import java.util.List;

import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** Reviews one test case of a design against the story, and a fixed one against the review of its previous version. */
public interface TestCaseReviewAgent extends GenericAiAgent<TestCaseReviewFeedback> {

    Result<String> review(@UserMessage List<Content> storyContextAndReviewRequest);

    @Override
    default String getAgentTaskDescription() {
        return "reviewing a test case";
    }

    @Description("The review of a single test case")
    record TestCaseReviewFeedback(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("The findings of the review, empty when there are none")
            @NotNull List<ReviewFinding> findings) implements FinalResult {

        public TestCaseReviewFeedback {
            findings = List.copyOf(requireNonNullElse(findings, List.of()));
        }
    }
}
