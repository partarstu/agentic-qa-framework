// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.KnowledgeSuggestionAgent;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.agents.KnowledgeSuggestionAgent.KnowledgeSuggestionResult;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.service.SuggestionService.ExecutionGraphContextBuilder;
import org.quaia.knowledge_graph.service.SuggestionService.PendingSuggestions;
import org.quaia.knowledge_graph.service.SuggestionService.SuggestionContext;
import org.quaia.utils.UiCommonUtils;

import java.awt.image.BufferedImage;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;

@ExtendWith(MockitoExtension.class)
class SuggestionServiceTest {
    private static final ImageContent SCREENSHOT = ImageContent.from("aW1hZ2U=", "image/png");

    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    private KnowledgeSuggestionAgent knowledgeSuggestionAgent;
    @Mock
    private UiTestAgentConfig uiTestAgentConfig;

    @Test
    void prepare_shouldBuildTheContextFromTheExecutedAndThePrecedingAtomicsAndCaptureTheScreen() {
        var executedAtomic = Procedure.createAtomic("open the dashboard", List.of(), "", List.of(), List.of(), false);
        var precedingAtomic = Procedure.createAtomic("click edit", List.of(), "", List.of(), List.of(), false);
        var testCase = new TestCase("Panels", List.of(), List.of(), List.of());
        var screen = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        when(knowledgeSuggestionAgent.getImageContentCreator(uiTestAgentConfig).createImageContent(screen)).thenReturn(SCREENSHOT);

        try (var contextBuilder = mockStatic(ExecutionGraphContextBuilder.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
             var screenCapture = mockStatic(UiCommonUtils.class)) {
            screenCapture.when(UiCommonUtils::captureScreen).thenReturn(screen);
            contextBuilder.when(() -> ExecutionGraphContextBuilder.buildExecutionGraphContext(testCase, List.of(executedAtomic),
                    List.of(precedingAtomic))).thenReturn("- Test case: Panels");

            var pending = buildService().prepare(new SuggestionContext(testCase, List.of(executedAtomic), List.of("the dashboard is open"),
                            List.of("user=admin"), ""),
                    "open the panel editor", List.of(precedingAtomic));

            assertThat(pending.procedureDescription()).isEqualTo("open the panel editor");
            assertThat(pending.screenshot()).isSameAs(SCREENSHOT);
            assertThat(pending.userMessage()).containsExactly(TextContent.from("""
                    ## Test case scenario
                    open the panel editor

                    ## Context
                    - Test case: Panels

                    ## States which currently hold
                    - the dashboard is open

                    ## Test data
                    - user=admin

                    ## Screenshot"""));
        }
    }

    @Test
    void load_shouldReturnTheAgentsSuggestions_whenTheAgentAnswers() {
        var suggestions = new KnowledgeSuggestionResult(List.of("the dashboard is open"), List.of(), List.of(), List.of(), List.of(), true);
        when(knowledgeSuggestionAgent.executeAndGetResult(any())).thenReturn(new OperationExecutionResult<>(SUCCESS, "ok", suggestions));

        assertThat(buildService().load(pending())).isSameAs(suggestions);
    }

    @Test
    void load_shouldReturnEmptySuggestions_whenTheAgentAnswersNothing() {
        when(knowledgeSuggestionAgent.executeAndGetResult(any())).thenReturn(new OperationExecutionResult<>(SUCCESS, "ok", null));

        assertThat(buildService().load(pending())).isEqualTo(KnowledgeSuggestionResult.empty());
    }

    @Test
    void load_shouldReturnEmptySuggestions_whenTheAgentFails() {
        when(knowledgeSuggestionAgent.executeAndGetResult(any())).thenThrow(new IllegalStateException("the model is unavailable"));

        assertThat(buildService().load(pending())).isEqualTo(KnowledgeSuggestionResult.empty());
    }

    @Test
    void load_shouldLetAPromptGuardRejectionPass_insteadOfReturningEmptySuggestions() {
        var rejection = new PromptGuardException("Prompt injection attack detected in the user prompt.");
        when(knowledgeSuggestionAgent.executeAndGetResult(any())).thenThrow(rejection);

        assertThatThrownBy(() -> buildService().load(pending())).isSameAs(rejection);
    }

    @Test
    @DisplayName("The suggestion message renders the scenario, the context, the current states, the test data and the expected results")
    void buildSuggestionUserMessage_shouldRenderEveryPartAsItsOwnSection() {
        var message = SuggestionService.buildSuggestionUserMessage("Log in", List.of("user=admin", "tenant=staging"),
                "The dashboard is shown", "- Test case: Order flow", List.of("the login page is open"));

        assertThat(message).isEqualTo("""
                ## Test case scenario
                Log in

                ## Context
                - Test case: Order flow

                ## States which currently hold
                - the login page is open

                ## Test data
                - user=admin
                - tenant=staging

                ## Expected results
                The dashboard is shown

                ## Screenshot""");
    }

    @Test
    @DisplayName("The suggestion message leaves out the current states, the test data and the expected results when there are none")
    void buildSuggestionUserMessage_shouldLeaveOutBlankSections() {
        var message = SuggestionService.buildSuggestionUserMessage("Log in", List.of(), "", "- Test case: Order flow", List.of());

        assertThat(message).doesNotContain("## Test data").doesNotContain("## Expected results")
                .doesNotContain("## States which currently hold")
                .endsWith("## Context\n- Test case: Order flow\n\n## Screenshot");
    }

    private SuggestionService buildService() {
        return new SuggestionService(knowledgeSuggestionAgent, uiTestAgentConfig);
    }

    private static PendingSuggestions pending() {
        return new PendingSuggestions("open the panel editor", List.of(TextContent.from("## Test case scenario")), SCREENSHOT);
    }

    @Nested
    class ExecutionGraphContextBuilderTests {
        @Test
        void buildExecutionGraphContext_shouldRenderTheTestCaseAndTheExecutedAndPlannedStepsAsListItems() {
            var testCase = new TestCase("Order flow", List.of(new Precondition("The user is logged in", List.of())), List.of(), List.of());
            var openOrders = Procedure.createAtomic("Open the orders", List.of(), "", List.of(), List.of("The order list is shown"), false);
            var selectOrder = Procedure.createAtomic("Select the order", List.of(), "", List.of(), List.of(), false);
            var cancelOrder = Procedure.createAtomic("Cancel the order", List.of(), "", List.of(), List.of(), false);

            var context = ExecutionGraphContextBuilder.buildExecutionGraphContext(testCase, List.of(openOrders, selectOrder),
                    List.of(cancelOrder));

            assertThat(context).isEqualTo("""
                    - Test case: Order flow
                    - Test case preconditions:
                      - The user is logged in
                    - Already executed atomic steps (scenarios) (in execution order):
                      1. Open the orders → effects: [The order list is shown]
                      2. Select the order
                    - Atomic steps (scenarios) that are planned to be executed (in execution order): 3. Cancel the order""");
        }

        @Test
        void buildExecutionGraphContext_shouldSayThatNothingWasExecuted_whenThereAreNoSteps() {
            var testCase = new TestCase("Order flow", List.of(), List.of(), List.of());

            var context = ExecutionGraphContextBuilder.buildExecutionGraphContext(testCase, List.of(), List.of());

            assertThat(context).isEqualTo("""
                    - Test case: Order flow
                    - Already executed atomic steps (scenarios) (in execution order): No procedures have executed yet — this is likely \
                    the first step being defined.""");
        }
    }
}
