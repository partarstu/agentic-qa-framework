// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent.DetailLevel;
import dev.langchain4j.data.message.TextContent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BaseUiAgent;
import org.quaia.agents.UiPreconditionVerificationAgent;
import org.quaia.agents.UiTestStepVerificationAgent;
import org.quaia.core.model.ModelFactory.ProviderRoute;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.dto.OperationExecutionResult.ExecutionStatus;
import org.quaia.dto.AspectVerificationResult;
import org.quaia.dto.AspectVerificationResult.AspectCheck;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.agents.BaseUiAgent.UiOperationExecutionResult;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.model.ImageContentCreator;
import org.quaia.model.VisualStateHolder.VisualState;
import org.quaia.model.VisualStateHolder;
import org.quaia.utils.UiCommonUtils;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VerificationToolsTest {

    @Mock
    private UiTestAgentConfig config;
    @Mock
    private UiTestStepVerificationAgent stepVerificationAgent;
    @Mock
    private UiPreconditionVerificationAgent preconditionVerificationAgent;

    private final BufferedImage beforeActionScreenshot = screenshotOfColor(0xFFFFFF);
    private TestExecutionContext context;
    private VisualStateHolder visualState;
    private VerificationTools verificationTools;
    private MockedStatic<UiCommonUtils> uiCommonUtils;

    @BeforeEach
    void setUp() {
        var screenshot = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        uiCommonUtils = mockStatic(UiCommonUtils.class);
        uiCommonUtils.when(UiCommonUtils::captureScreen).thenReturn(screenshot);
        context = new TestExecutionContext(StreamingEventEmitter.NOOP);
        visualState = new VisualStateHolder(new VisualState(screenshot));
        verificationTools = new VerificationTools(config);
        lenient().when(config.getVerificationRetryPolicy()).thenReturn(new RetryPolicy(1, 0, 0));
    }

    @AfterEach
    void tearDown() {
        uiCommonUtils.close();
    }

    @Test
    void verifyTestStep_shouldRenderTheDataTheHierarchyAndTheContextDataIntoTheUserMessage() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(stepVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(stepVerificationAgent, verificationResult());
        context.addSharedData("orderId", "4711");

        var result = verificationTools.verifyTestStep("the dashboard is shown", "Log in", "user=admin", context, visualState,
                beforeActionScreenshot, stepVerificationAgent, "## Procedure hierarchy\nInnermost first.");

        assertThat(result.success()).isTrue();
        assertThat(capturedTestStepMessage()).isEqualTo("""
                Verify that the expected results from the "Expected results" section are met.

                ## Expected results
                the dashboard is shown

                ## Action executed before this verification
                Log in

                ## Data relevant to this action
                user=admin

                ## Procedure hierarchy
                Innermost first.

                ## Test execution context data
                [{"entries":[{"name":"orderId","value":"4711","source":"stored during execution"}]}]""");
    }

    @Test
    void verifyTestStep_shouldLetAPromptGuardRejectionPassWithoutRetrying_soThatItEndsTheTask() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(stepVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        when(config.getVerificationRetryPolicy()).thenReturn(new RetryPolicy(5, 0, 60_000));
        var rejection = new PromptGuardException("Prompt injection attack detected in the user prompt.");
        when(stepVerificationAgent.executeAndGetResult(any())).thenThrow(rejection);

        assertThatThrownBy(() -> verificationTools.verifyTestStep("the dashboard is shown", "Log in", "", context, visualState,
                beforeActionScreenshot, stepVerificationAgent, "")).isSameAs(rejection);
        verify(stepVerificationAgent, times(1)).executeAndGetResult(any());
    }

    @Test
    void verifyTestStep_shouldFail_whenOneOfTheListedItemsIsNotDisplayed() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(stepVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(stepVerificationAgent, new UiOperationExecutionResult<>(ExecutionStatus.SUCCESS, "ok", aspects(
                new AspectCheck("the option 'Small' is offered", "'Small' is shown", true),
                new AspectCheck("the option 'Medium' is offered", "'Medium' is shown", true),
                new AspectCheck("the option 'Large' is offered", "'Large' is shown", true),
                new AspectCheck("the option 'Extra large' is offered", "no 'Extra large' option is shown", false)), null));

        var result = verificationTools.verifyTestStep("The control offers the four options 'Small', 'Medium', 'Large' and 'Extra large'",
                "Open the 'Cell height' control", "", context, visualState, beforeActionScreenshot, stepVerificationAgent, "");

        assertThat(result.success()).isFalse();
        assertThat(result.message()).isEqualTo("Not met:\n- the option 'Extra large' is offered: no 'Extra large' option is shown");
    }

    @Test
    void verifyTestStep_shouldFail_whenTheModelChecksNoAspect() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(stepVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(stepVerificationAgent,
                new UiOperationExecutionResult<>(ExecutionStatus.SUCCESS, "ok", new AspectVerificationResult(null, "Looks fine"), null));

        var result = verificationTools.verifyTestStep("the dashboard is shown", "Log in", "", context, visualState,
                beforeActionScreenshot, stepVerificationAgent, "");

        assertThat(result.success()).isFalse();
        assertThat(result.message()).isEqualTo("The verification checked no aspect of the expected state.\nLooks fine");
    }

    @Test
    void verifyTestStep_shouldOmitTheDataAndContextSections_whenTheyAreBlank() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(stepVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(stepVerificationAgent, verificationResult());

        verificationTools.verifyTestStep("the dashboard is shown", "Log in", "", context, visualState, beforeActionScreenshot,
                stepVerificationAgent, "");

        assertThat(capturedTestStepMessage()).isEqualTo("""
                Verify that the expected results from the "Expected results" section are met.

                ## Expected results
                the dashboard is shown

                ## Action executed before this verification
                Log in""");
    }

    @Test
    void verifyTestStep_shouldKeepAllLinesOfMultiLineExpectedResultsInTheirSectionAndEscapeTheirHeadings() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(stepVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(stepVerificationAgent, verificationResult());

        verificationTools.verifyTestStep("The dashboard is shown\n## The 'Sales' tab is selected", "Log in", "", context,
                visualState, beforeActionScreenshot, stepVerificationAgent, "");

        assertThat(capturedTestStepMessage()).contains("""
                ## Expected results
                The dashboard is shown
                \\## The 'Sales' tab is selected

                ## Action executed before this verification""");
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifyTestStep_shouldSendTheSameBeforeScreenshotAndAFreshAfterScreenshot_onEveryAttempt() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        when(stepVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        when(config.getVerificationRetryPolicy()).thenReturn(new RetryPolicy(1, 0, 10_000));
        var firstAfterScreenshot = screenshotOfColor(0xFF0000);
        var secondAfterScreenshot = screenshotOfColor(0x00FF00);
        uiCommonUtils.when(UiCommonUtils::captureScreen).thenReturn(firstAfterScreenshot, secondAfterScreenshot);
        when(stepVerificationAgent.executeAndGetResult(any())).thenAnswer(invocation -> {
            invocation.<Supplier<?>>getArgument(0).get();
            return new UiOperationExecutionResult<>(ExecutionStatus.SUCCESS, "ok",
                    aspects(new AspectCheck("the map is zoomed in", "the map shows the whole country", false)), null);
        }).thenAnswer(invocation -> {
            invocation.<Supplier<?>>getArgument(0).get();
            return verificationResult();
        });

        var result = verificationTools.verifyTestStep("the map is zoomed in", "Zoom in", "", context, visualState,
                beforeActionScreenshot, stepVerificationAgent, "");

        assertThat(result.success()).isTrue();
        ArgumentCaptor<List<Content>> screenshots = ArgumentCaptor.forClass(List.class);
        verify(stepVerificationAgent, times(2)).verify(any(), screenshots.capture());
        var beforeActionImage = imageContentCreator.createImageContent(beforeActionScreenshot);
        assertThat(screenshots.getAllValues()).containsExactly(
                List.of(TextContent.from("## Screenshot before the action"), beforeActionImage,
                        TextContent.from("## Screenshot after the action"), imageContentCreator.createImageContent(firstAfterScreenshot)),
                List.of(TextContent.from("## Screenshot before the action"), beforeActionImage,
                        TextContent.from("## Screenshot after the action"), imageContentCreator.createImageContent(secondAfterScreenshot)));
    }

    @Test
    void verifyPrecondition_shouldRenderTheStepHierarchyIntoTheUserMessage() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(preconditionVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(preconditionVerificationAgent, verificationResult());

        var result = verificationTools.verifyPrecondition("the user is logged in", context, visualState, preconditionVerificationAgent,
                "user=admin", "## Procedure hierarchy\nInnermost first.");

        assertThat(result.success()).isTrue();
        assertThat(capturedPreconditionMessage()).isEqualTo("""
                Verify that the precondition from the "Precondition" section is met.

                ## Precondition
                the user is logged in

                ## Data relevant to this precondition
                user=admin

                ## Procedure hierarchy
                Innermost first.

                ## Screenshot""");
    }

    @Test
    void verifyPrecondition_shouldRenderTheContextData_whenTheContextHoldsAny() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(preconditionVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(preconditionVerificationAgent, verificationResult());
        context.addSharedData("orderId", "4711");

        verificationTools.verifyPrecondition("the user is logged in", context, visualState, preconditionVerificationAgent, "", "");

        assertThat(capturedPreconditionMessage())
                .endsWith("""
                        ## Test execution context data
                        [{"entries":[{"name":"orderId","value":"4711","source":"stored during execution"}]}]

                        ## Screenshot""");
    }

    @Test
    void verifyPrecondition_shouldOmitEverySection_whenTheDataTheHierarchyAndTheContextAreBlank() {
        var imageContentCreator = new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000);
        lenient().when(preconditionVerificationAgent.getImageContentCreator(any())).thenReturn(imageContentCreator);
        runSupplierAndReturn(preconditionVerificationAgent, verificationResult());

        verificationTools.verifyPrecondition("the user is logged in", context, visualState, preconditionVerificationAgent, "", "");

        assertThat(capturedPreconditionMessage()).isEqualTo("""
                Verify that the precondition from the "Precondition" section is met.

                ## Precondition
                the user is logged in

                ## Screenshot""");
    }

    @SuppressWarnings("unchecked")
    private String capturedTestStepMessage() {
        ArgumentCaptor<List<Content>> message = ArgumentCaptor.forClass(List.class);
        verify(stepVerificationAgent).verify(message.capture(), any());
        return singleText(message.getValue());
    }

    @SuppressWarnings("unchecked")
    private String capturedPreconditionMessage() {
        ArgumentCaptor<List<Content>> message = ArgumentCaptor.forClass(List.class);
        verify(preconditionVerificationAgent).verify(message.capture(), any());
        return singleText(message.getValue());
    }

    private static String singleText(List<Content> userMessage) {
        assertThat(userMessage).singleElement().isInstanceOf(TextContent.class);
        return ((TextContent) userMessage.getFirst()).text();
    }

    /**
     * Makes the mocked agent run the operation supplier, so the user message {@link VerificationTools} assembles actually
     * reaches the agent and can be captured.
     */
    private static void runSupplierAndReturn(BaseUiAgent<AspectVerificationResult> agent,
                                             UiOperationExecutionResult<AspectVerificationResult> result) {
        when(agent.executeAndGetResult(any())).thenAnswer(invocation -> {
            invocation.<Supplier<?>>getArgument(0).get();
            return result;
        });
    }

    private static BufferedImage screenshotOfColor(int rgb) {
        var screenshot = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        screenshot.setRGB(0, 0, rgb);
        return screenshot;
    }

    private static AspectVerificationResult aspects(AspectCheck... checks) {
        return new AspectVerificationResult(List.of(checks), null);
    }

    private static UiOperationExecutionResult<AspectVerificationResult> verificationResult() {
        return new UiOperationExecutionResult<>(ExecutionStatus.SUCCESS, "ok",
                aspects(new AspectCheck("the expected state", "the expected state is shown", true)), null);
    }
}
