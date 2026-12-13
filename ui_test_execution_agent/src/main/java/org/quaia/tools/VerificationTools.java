// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.service.Result;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.agents.BaseUiAgent;
import org.quaia.agents.UiPreconditionVerificationAgent;
import org.quaia.agents.UiTestStepVerificationAgent;
import org.quaia.UiTestAgentConfig;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.dto.VerificationExecutionResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.error.RetryPolicy.Outcome;
import org.quaia.core.error.RetryPolicy.Outcome.Done;
import org.quaia.core.error.RetryPolicy.Outcome.Retryable;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.agents.BaseUiAgent.UiOperationExecutionResult;
import org.quaia.dto.AspectVerificationResult;
import org.quaia.model.VisualStateHolder.VisualState;
import org.quaia.model.VisualStateHolder;

import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static java.time.Instant.now;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.getDurationInMillis;
import static org.quaia.utils.UiCommonUtils.captureScreen;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.heading;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.utils.UserMessageSections.ACTION_DATA_LABEL;
import static org.quaia.core.model.TestExecutionContext.EXECUTION_CONTEXT_DATA_LABEL;
import static org.quaia.core.model.TestExecutionContext.PRECONDITION_DATA_LABEL;
import static org.quaia.utils.UserMessageSections.PRECONDITION_LABEL;
import static org.quaia.utils.UserMessageSections.SCREENSHOT_LABEL;
import static java.util.Objects.requireNonNull;

@Singleton
public class VerificationTools {
    private static final Logger LOG = LoggerFactory.getLogger(VerificationTools.class);
    private static final String BEFORE_ACTION_SCREENSHOT_LABEL = "Screenshot before the action";
    private static final String AFTER_ACTION_SCREENSHOT_LABEL = "Screenshot after the action";
    private static final String EXPECTED_RESULTS_LABEL = "Expected results";
    private static final String EXECUTED_ACTION_LABEL = "Action executed before this verification";

    private final UiTestAgentConfig uiTestAgentConfig;

    @Inject
    public VerificationTools(UiTestAgentConfig uiTestAgentConfig) {
        this.uiTestAgentConfig = requireNonNull(uiTestAgentConfig, "uiTestAgentConfig");
    }

    /**
     * Verifies a test step, where {@code stepHierarchy} is the rendered composite chain plus the step's notes (see {@code
     * AncestorChainRenderer}), empty for a step executed on its own.
     */
    public VerificationExecutionResult verifyTestStep(String verificationDescription, String actionDescription,
                                                      String actionTestData, TestExecutionContext context,
                                                      VisualStateHolder visualState, BufferedImage beforeActionScreenshot,
                                                      UiTestStepVerificationAgent verificationAgent, String stepHierarchy) {

        LOG.info("Starting the retriable verification that: '{}'", verificationDescription);
        Supplier<Result<?>> operation = () -> {
            var screenshot = captureScreen();
            visualState.set(new VisualState(screenshot));
            var message = buildTestStepVerificationMessage(verificationDescription, actionDescription, actionTestData,
                    context.renderSharedData(), stepHierarchy);
            var imageContentCreator = verificationAgent.getImageContentCreator(uiTestAgentConfig);
            return verificationAgent.verify(userMessageContents(message), List.of(
                    TextContent.from(heading(SECTION_LEVEL, BEFORE_ACTION_SCREENSHOT_LABEL)),
                    imageContentCreator.createImageContent(beforeActionScreenshot),
                    TextContent.from(heading(SECTION_LEVEL, AFTER_ACTION_SCREENSHOT_LABEL)),
                    imageContentCreator.createImageContent(screenshot)));
        };
        return executeVerificationWithRetry(verificationAgent, operation, "Verification");
    }

    /**
     * Verifies a precondition, where {@code stepHierarchy} is the rendered composite chain plus the precondition's notes (see
     * {@code AncestorChainRenderer}), empty for one executed on its own.
     */
    public VerificationExecutionResult verifyPrecondition(String preconditionDescription, TestExecutionContext context,
                                                          VisualStateHolder visualState,
                                                          UiPreconditionVerificationAgent preconditionVerificationAgent,
                                                          String relevantData, String stepHierarchy) {

        LOG.info("Verifying if precondition was successfully executed: '{}'", preconditionDescription);
        Supplier<Result<?>> operation = () -> {
            var screenshot = captureScreen();
            visualState.set(new VisualState(screenshot));
            var message = buildPreconditionVerificationMessage(preconditionDescription, context.renderSharedData(), relevantData,
                    stepHierarchy);
            return preconditionVerificationAgent.verify(userMessageContents(message),
                    preconditionVerificationAgent.getImageContentCreator(uiTestAgentConfig).createImageContent(screenshot));
        };
        return executeVerificationWithRetry(preconditionVerificationAgent, operation, "Precondition verification");
    }

    private static String buildTestStepVerificationMessage(String verificationDescription, String actionDescription,
                                                           String actionTestData, String sharedData, String stepHierarchy) {
        return joinSections(
                "Verify that the expected results from the \"%s\" section are met.".formatted(EXPECTED_RESULTS_LABEL),
                section(SECTION_LEVEL, EXPECTED_RESULTS_LABEL, verificationDescription),
                section(SECTION_LEVEL, EXECUTED_ACTION_LABEL, actionDescription),
                section(SECTION_LEVEL, ACTION_DATA_LABEL, actionTestData),
                stepHierarchy,
                section(SECTION_LEVEL, EXECUTION_CONTEXT_DATA_LABEL, sharedData));
    }

    private static String buildPreconditionVerificationMessage(String preconditionDescription, String sharedData, String relevantData,
                                                               String stepHierarchy) {
        return joinSections(
                "Verify that the precondition from the \"%s\" section is met.".formatted(PRECONDITION_LABEL),
                section(SECTION_LEVEL, PRECONDITION_LABEL, preconditionDescription),
                section(SECTION_LEVEL, PRECONDITION_DATA_LABEL, relevantData),
                stepHierarchy,
                section(SECTION_LEVEL, EXECUTION_CONTEXT_DATA_LABEL, sharedData),
                heading(SECTION_LEVEL, SCREENSHOT_LABEL));
    }

    private VerificationExecutionResult executeVerificationWithRetry(
            BaseUiAgent<AspectVerificationResult> agent,
            Supplier<Result<?>> operation,
            String label) {

        RetryPolicy retryPolicy = uiTestAgentConfig.getVerificationRetryPolicy();
        Instant start = now();
        try {
            return retryPolicy.run(LOG, () -> verifyOnce(agent, operation, label, start));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("%s was cancelled.".formatted(label), e);
        }
    }

    private Outcome<VerificationExecutionResult> verifyOnce(BaseUiAgent<AspectVerificationResult> agent,
                                                            Supplier<Result<?>> operation, String label, Instant start) {
        try {
            var result = (UiOperationExecutionResult<AspectVerificationResult>) agent.executeAndGetResult(operation);
            if (!result.isSuccess()) {
                return new Done<>(new VerificationExecutionResult(false, result.getMessage()));
            }
            var aspectVerification = result.getResultPayload();
            var verification = aspectVerification != null ? aspectVerification.toVerificationResult() : null;
            if (verification != null && verification.success()) {
                LOG.info("{} complete within {} millis.", label, getDurationInMillis(start));
                return new Done<>(verification);
            }
            return new Retryable<>("%s did not pass".formatted(label), () -> {
                LOG.warn("{} timed out. Returning the latest result.", label);
                return verification != null ? verification : new VerificationExecutionResult(false, "%s timed out.".formatted(label));
            });
        } catch (AgentInterruptedException | PromptGuardException | CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.error("Unexpected error during {}", label, e);
            var failure = new VerificationExecutionResult(false, "Error during %s: %s".formatted(label, e.getMessage()));
            return new Retryable<>("%s failed: %s".formatted(label, e.getMessage()), () -> failure);
        }
    }
}