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
import org.quaia.agents.ClassificationAgent.ClassifiedTestCases;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.TestCaseType;

import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Objects.requireNonNull;
import static org.quaia.core.dto.FinalResult.LLM_COMMENTS_DESCRIPTION;

/** Classifies the saved test cases of a design by type and automation capability and labels them accordingly. */
public interface ClassificationAgent extends GenericAiAgent<ClassifiedTestCases> {

    Result<String> classify(@UserMessage List<Content> testCases);

    @Override
    default String getAgentTaskDescription() {
        return "classifying the saved test cases";
    }

    @Description("The classified test cases")
    record ClassifiedTestCases(
            @JsonProperty(required = false)
            @Description(LLM_COMMENTS_DESCRIPTION)
            @Nullable String llmComments,
            @Description("Every classified test case")
            @NotNull List<ClassifiedTestCase> testCases) implements FinalResult {

        public ClassifiedTestCases {
            testCases = List.copyOf(requireNonNull(testCases, "testCases is required"));
        }

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static ClassifiedTestCases endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) ClassifiedTestCases result) {
            return result;
        }
    }

    @Description("A test case with its type, its automation capability and the labels added to it")
    record ClassifiedTestCase(
            @Description("The Jira issue key of the test case")
            @NotNull String issueKey,
            @Description("The name of the test case")
            @NotNull String name,
            @Description("The type of the test case")
            @NotNull TestCaseType testType,
            @Description("How far the test case can be automated")
            @NotNull AutomationCapability automationCapability,
            @Description("The labels added to the test case")
            @NotNull List<String> labels,
            @Description("Any comments regarding which tools you used, with which arguments and why")
            @NotNull String toolUseComment) {

        public ClassifiedTestCase {
            labels = List.copyOf(requireNonNull(labels, "labels is required"));
        }
    }

    /** How far a test case can be automated. */
    enum AutomationCapability {
        AUTOMATED, SEMI_AUTOMATED, MANUAL
    }
}
