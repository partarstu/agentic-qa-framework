// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.jetbrains.annotations.Nullable;
import org.jspecify.annotations.NonNull;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.knowledge_graph.StepExecutionOrchestrator.AtomicStepExecutionContext;
import org.quaia.knowledge_graph.execution.AncestorChainRenderer;
import org.quaia.knowledge_graph.execution.ExecutionItem.PreconditionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.TestStepItem;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.knowledge_graph.model.node.UiElement.ElementLocationHistory;

import java.util.List;

import static org.quaia.core.model.TestExecutionContext.EXECUTION_CONTEXT_DATA_LABEL;
import static org.quaia.core.model.TestExecutionContext.PRECONDITION_DATA_LABEL;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.bulletList;
import static org.quaia.core.utils.MarkdownSections.heading;
import static org.quaia.core.utils.MarkdownSections.joinLines;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.listItem;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.utils.UserMessageSections.ACTION_DATA_LABEL;
import static org.quaia.utils.UserMessageSections.ACTION_LABEL;
import static org.quaia.utils.UserMessageSections.ADDITIONAL_INFO_LABEL;
import static org.quaia.utils.UserMessageSections.PRECONDITION_LABEL;
import static org.quaia.utils.UserMessageSections.SCREENSHOT_LABEL;
import static org.quaia.utils.UserMessageSections.TARGET_ELEMENT_ID_LABEL;

/** Builds the user messages that ask the action agents to execute an atomic precondition or test step. */
final class StepPrompts {
    private StepPrompts() {
    }

    static @NonNull String preconditionExecutionMessage(TestExecutionContext context, PreconditionItem item, Procedure precondition,
                                                        String relevantData, String elementAlias,
                                                        AtomicStepExecutionContext stepExecutionContext) {
        return joinSections(
                "Execute the precondition from the \"%s\" section.".formatted(PRECONDITION_LABEL),
                section(SECTION_LEVEL, PRECONDITION_LABEL, precondition.description()),
                section(SECTION_LEVEL, PRECONDITION_DATA_LABEL, relevantData),
                section(SECTION_LEVEL, ADDITIONAL_INFO_LABEL, precondition.additionalInfo()),
                AncestorChainRenderer.renderChain(stepExecutionContext.ancestorChain(), item),
                executionContext(context, elementAlias, stepExecutionContext),
                heading(SECTION_LEVEL, SCREENSHOT_LABEL));
    }

    static @NonNull String testStepActionMessage(TestExecutionContext context, TestStepItem item, Procedure atomic, String testDataString,
                                                 String elementAlias, AtomicStepExecutionContext stepExecutionContext) {
        return joinSections(
                "Execute the action from the \"%s\" section.".formatted(ACTION_LABEL),
                section(SECTION_LEVEL, ACTION_LABEL, atomic.description()),
                section(SECTION_LEVEL, ACTION_DATA_LABEL, testDataString),
                section(SECTION_LEVEL, ADDITIONAL_INFO_LABEL, atomic.additionalInfo()),
                AncestorChainRenderer.renderChain(stepExecutionContext.ancestorChain(), item),
                executionContext(context, elementAlias, stepExecutionContext),
                heading(SECTION_LEVEL, SCREENSHOT_LABEL));
    }

    private static String executionContext(TestExecutionContext context, @Nullable String elementAlias,
                                           AtomicStepExecutionContext stepExecutionContext) {
        return joinSections(section(SECTION_LEVEL, EXECUTION_CONTEXT_DATA_LABEL, context.renderSharedData()),
                section(SECTION_LEVEL, TARGET_ELEMENT_ID_LABEL, elementAlias),
                targetElementDetails(stepExecutionContext.targetElement()),
                locationHistory(stepExecutionContext.locationHistory()),
                knownExecutionIssues(stepExecutionContext.failureHints()));
    }

    private static String knownExecutionIssues(@Nullable List<String> failureHints) {
        return section(SECTION_LEVEL, "Known issues with this procedure", failureHints == null ? "" : bulletList(failureHints));
    }

    private static String locationHistory(@Nullable ElementLocationHistory history) {
        if (history == null) {
            return "";
        }
        return section(SECTION_LEVEL, "Target UI element location history", joinLines(
                listItem("Stability score", history.stabilityScore()),
                listItem("Average location time", "%s ms".formatted(history.avgLocationTimeMs())),
                listItem("Average retries count", history.locationRetriesCount())));
    }

    private static String targetElementDetails(@Nullable UiElement targetElement) {
        if (targetElement == null) {
            return "";
        }
        return section(SECTION_LEVEL, "Target UI element details", joinLines(
                listItem("Name", targetElement.name()),
                listItem("Description", targetElement.description()),
                listItem("Location details", targetElement.locationDetails()),
                listItem("Enclosing component (the component containing this UI element, e.g. a page, dialog, form, panel or pop-up)",
                        targetElement.parentElementSummary()),
                listItem("Depends on data", targetElement.isDataDependent() ? "yes" : "no")));
    }
}
