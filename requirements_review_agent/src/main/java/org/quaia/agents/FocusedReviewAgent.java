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
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.utils.CommonUtils;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** Reviews a Jira issue with its attachments and reference documentation within one focus area. */
public interface FocusedReviewAgent extends GenericAiAgent<FocusedReviewAgent.ReviewFindings> {

    Result<String> review(@UserMessage List<Content> focusAreaAndMaterial);

    @Override
    default String getAgentTaskDescription() {
        return "reviewing the requirements of a Jira issue within one focus area";
    }

    /** How much an unfixed finding harms the issue. */
    enum Severity {
        MAJOR, MINOR
    }

    @Description("the findings of a requirements review")
    record ReviewFindings(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("every finding of the review, MAJOR findings before MINOR ones and the most important first within a "
                    + "severity; empty when the review found nothing")
            @NotNull List<ReviewFinding> findings) implements FinalResult {

        public ReviewFindings {
            findings = List.copyOf(requireNonNull(findings, "findings is required"));
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static ReviewFindings endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) ReviewFindings result) {
            return result;
        }
    }

    @Description("one finding of a requirements review")
    record ReviewFinding(
            @Description("MAJOR when the finding, left unfixed, leads to wrong, missing or untestable behaviour; MINOR for any other "
                    + "finding")
            @NotNull Severity severity,
            @Description("the part of the Jira issue the finding concerns, e.g. 'Summary', 'Acceptance criterion 2' or the file name "
                    + "of an attachment")
            @NotNull String storyPart,
            @Description("the problem, specific to the Jira issue")
            @NotNull String problem,
            @Description("the concrete change of the Jira issue that resolves the problem")
            @NotNull String suggestedChange,
            @JsonProperty(required = false)
            @Description("the labels of the retrieved reference documentation parts the finding relies on, each exactly as its "
                    + "'Reference documentation: ' header gives it after that prefix; empty when the finding relies on none")
            @Nullable List<String> referenceDocumentation,
            @JsonProperty(required = false)
            @Description("only when merging reviews: the labels of every review focus area whose review reported this finding")
            @Nullable List<String> focusAreas) {

        public ReviewFinding {
            requireNonNull(severity, "severity is required");
            requireText(storyPart, "storyPart");
            requireText(problem, "problem");
            requireText(suggestedChange, "suggestedChange");
            referenceDocumentation = List.copyOf(requireNonNullElse(referenceDocumentation, List.of()));
            focusAreas = List.copyOf(requireNonNullElse(focusAreas, List.of()));
        }

        /** The same finding, raised by the given focus areas. */
        public @NotNull ReviewFinding raisedBy(@NotNull List<String> raisingFocusAreas) {
            return new ReviewFinding(severity, storyPart, problem, suggestedChange, referenceDocumentation, raisingFocusAreas);
        }

        /** The same finding, citing the given reference documentation parts. */
        public @NotNull ReviewFinding citing(@NotNull List<String> citedParts) {
            return new ReviewFinding(severity, storyPart, problem, suggestedChange, citedParts, focusAreas);
        }

        private static void requireText(@Nullable String text, String component) {
            if (CommonUtils.isBlank(text)) {
                throw new IllegalArgumentException("%s of a finding must not be blank".formatted(component));
            }
        }
    }
}
