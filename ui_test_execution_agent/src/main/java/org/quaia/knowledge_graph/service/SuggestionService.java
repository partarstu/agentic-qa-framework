// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.KnowledgeSuggestionAgent;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.agents.KnowledgeSuggestionAgent.KnowledgeSuggestionResult;
import org.quaia.knowledge_graph.model.node.Procedure;

import java.util.List;

import static java.lang.String.join;
import static java.util.stream.Collectors.joining;
import static java.util.stream.IntStream.range;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.bulletList;
import static org.quaia.core.utils.MarkdownSections.heading;
import static org.quaia.core.utils.MarkdownSections.joinLines;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.listItem;
import static org.quaia.core.utils.MarkdownSections.nestedList;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.knowledge_graph.service.SuggestionService.ExecutionGraphContextBuilder.buildExecutionGraphContext;
import static org.quaia.utils.UiCommonUtils.captureScreen;
import static org.quaia.utils.UserMessageSections.SCREENSHOT_LABEL;

/** Asks the knowledge suggestion agent for the prerequisites, effects and child steps of a procedure being created. */
@UiAgentRequestScope
public class SuggestionService {
    private static final Logger LOG = LoggerFactory.getLogger(SuggestionService.class);
    static final String CURRENT_EFFECTS_LABEL = "States which currently hold";

    private final KnowledgeSuggestionAgent knowledgeSuggestionAgent;
    private final UiTestAgentConfig uiTestAgentConfig;

    public SuggestionService(KnowledgeSuggestionAgent knowledgeSuggestionAgent, UiTestAgentConfig uiTestAgentConfig) {
        this.knowledgeSuggestionAgent = knowledgeSuggestionAgent;
        this.uiTestAgentConfig = uiTestAgentConfig;
    }

    /**
     * Captures the screen for the suggestions on a procedure executed after the run's atomics and {@code precedingAtomics}, so
     * that nothing shown while they load appears in the screenshot.
     */
    public PendingSuggestions prepare(SuggestionContext context, String procedureDescription, List<Procedure> precedingAtomics) {
        var agentContext = buildExecutionGraphContext(context.testCase(), context.executedAtomics(), precedingAtomics);
        var screenshot = knowledgeSuggestionAgent.getImageContentCreator(uiTestAgentConfig).createImageContent(captureScreen());
        var userMessage = userMessageContents(buildSuggestionUserMessage(procedureDescription, context.testData(),
                context.expectedResults(), agentContext, context.currentEffects()));
        return new PendingSuggestions(procedureDescription, userMessage, screenshot);
    }

    /** Asks the agent, returning empty suggestions when it fails or answers nothing. */
    public KnowledgeSuggestionResult load(PendingSuggestions pending) {
        try {
            var result = knowledgeSuggestionAgent.executeAndGetResult(
                    () -> knowledgeSuggestionAgent.suggest(pending.userMessage(), pending.screenshot()));
            var payload = result.getResultPayload();
            if (payload != null) {
                return payload;
            }
            LOG.warn("Knowledge Suggestion Agent returned no result for '{}'", pending.procedureDescription());
        } catch (PromptGuardException e) {
            throw e;
        } catch (Exception e) {
            LOG.warn("Suggestion loading failed for '{}': {}", pending.procedureDescription(), e.getMessage(), e);
        }
        return KnowledgeSuggestionResult.empty();
    }

    static String buildSuggestionUserMessage(String itemDescription, List<String> testData, String expectedResults,
                                             String agentContext, List<String> currentEffects) {
        return joinSections(
                section(SECTION_LEVEL, "Test case scenario", itemDescription),
                section(SECTION_LEVEL, "Context", agentContext),
                section(SECTION_LEVEL, CURRENT_EFFECTS_LABEL, bulletList(currentEffects)),
                section(SECTION_LEVEL, "Test data", bulletList(testData)),
                section(SECTION_LEVEL, "Expected results", expectedResults),
                heading(SECTION_LEVEL, SCREENSHOT_LABEL));
    }

    /**
     * What the suggestions of one knowledge collection flow are based on, besides the procedure and its preceding atomics;
     * {@code currentEffects} are the phrases of the effects which hold in the run before the procedure.
     */
    public record SuggestionContext(TestCase testCase, List<Procedure> executedAtomics, List<String> currentEffects,
                                    List<String> testData, String expectedResults) {
        public SuggestionContext {
            currentEffects = List.copyOf(currentEffects);
        }
    }

    public record PendingSuggestions(String procedureDescription, List<Content> userMessage, ImageContent screenshot) {
    }

    /**
     * Builds projected execution graph context strings for AI suggestion prompts.
     */
    static class ExecutionGraphContextBuilder {
        private static final String NO_PROCEDURES_EXECUTED =
                "No procedures have executed yet — this is likely the first step being defined.";

        private ExecutionGraphContextBuilder() {
        }

        /**
         * Renders the test case and every atomic procedure already executed and to be executed, in chronological order, as Markdown
         * list items for the AI suggestions agent.
         *
         * @param executedAtomics   atomic procedures already executed during this test run, in order
         * @param precedingAtomics  atomic procedures that will execute before the new one (preceding siblings, flattened)
         */
        public static String buildExecutionGraphContext(TestCase testCase, List<Procedure> executedAtomics,
                                                        List<Procedure> precedingAtomics) {
            var preconditions = testCase.preconditions().stream().map(Precondition::description).toList();
            var executedSteps = executedAtomics.isEmpty() && precedingAtomics.isEmpty()
                    ? NO_PROCEDURES_EXECUTED
                    : renderAtomicEntries(executedAtomics, 1);
            return joinLines(
                    listItem("Test case", testCase.name()),
                    nestedList("Test case preconditions", preconditions),
                    listItem("Already executed atomic steps (scenarios) (in execution order)", executedSteps),
                    listItem("Atomic steps (scenarios) that are planned to be executed (in execution order)",
                            renderAtomicEntries(precedingAtomics, executedAtomics.size() + 1)));
        }

        private static String renderAtomicEntries(List<Procedure> atomics, int firstNumber) {
            return range(0, atomics.size())
                    .mapToObj(index -> renderAtomicEntry(firstNumber + index, atomics.get(index)))
                    .collect(joining("\n"));
        }

        private static String renderAtomicEntry(int number, Procedure procedure) {
            var entry = "%d. %s".formatted(number, procedure.description());
            var effects = procedure.effects();
            return effects.isEmpty() ? entry : "%s → effects: [%s]".formatted(entry, join(", ", effects));
        }
    }
}
