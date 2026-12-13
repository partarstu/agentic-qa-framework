// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.quaia.config.scopes.UiAgentRequestScope;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.*;
import org.quaia.core.dto.*;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.panel.OperatorPrompts.RerunOptions.Halt;
import org.quaia.agents.BaseUiAgent.UiOperationExecutionResult;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.tools.ElementLocatorTools.ElementLocationException;
import org.quaia.knowledge_graph.execution.AncestorChainRenderer;
import org.quaia.knowledge_graph.execution.ExecutionItem.PreconditionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.TestStepItem;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.Procedure.TimingProfile;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.knowledge_graph.model.node.UiElement.ElementLocationHistory;
import org.quaia.knowledge_graph.service.KnowledgeIngestionService;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.knowledge_graph.service.UiElementAliasRegistry;
import org.quaia.model.VisualStateHolder.VisualState;
import org.quaia.model.VisualStateHolder;
import org.quaia.knowledge_graph.execution.ExecutionItem;
import org.quaia.panel.OperatorPrompts;
import org.quaia.tools.LocatedElements;
import org.quaia.tools.VerificationTools;

import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static java.time.Duration.between;
import static java.time.Instant.now;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.*;
import static org.quaia.panel.OperatorPrompts.ProcedureExecutionConfirmationResult.Decision.HALTED;
import static org.quaia.utils.UiCommonUtils.captureScreen;
import static org.quaia.core.utils.CommonUtils.*;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.knowledge_graph.StepPrompts.preconditionExecutionMessage;
import static org.quaia.knowledge_graph.StepPrompts.testStepActionMessage;
import static org.quaia.knowledge_graph.SupervisedDecisions.ancestorDescriptions;
import static org.quaia.knowledge_graph.SupervisedDecisions.itemContext;

@UiAgentRequestScope
public class StepExecutionOrchestrator {
    private static final Logger LOG = LoggerFactory.getLogger(StepExecutionOrchestrator.class);
    static final String NO_VERIFICATION_REQUIRED = "No verification required";

    private final VerificationTools verificationTools;
    private final UiTestAgentConfig uiTestAgentConfig;
    private final ProcedureKnowledgeCollectionService procedureKnowledgeCollectionService;
    private final KnowledgeService knowledgeService;
    private final KnowledgeIngestionService knowledgeIngestionService;
    private final UiTestStepActionAgent testStepActionAgent;
    private final UiPreconditionActionAgent preconditionActionAgent;
    private final UiTestStepVerificationAgent testStepVerificationAgent;
    private final UiPreconditionVerificationAgent preconditionVerificationAgent;
    private final UiElementAliasRegistry uiElementAliasRegistry;
    private final VisualStateHolder visualState;
    private final OperatorPrompts operatorPrompts;
    private final long actionVerificationDelayMillis;
    private final SupervisedDecisions supervisedDecisions;
    private final LocatedElements locatedElements;

    public StepExecutionOrchestrator(VerificationTools verificationTools,
                                     UiTestAgentConfig uiTestAgentConfig,
                                     ProcedureKnowledgeCollectionService procedureKnowledgeCollectionService,
                                     KnowledgeService knowledgeService,
                                     KnowledgeIngestionService knowledgeIngestionService,
                                     UiTestStepActionAgent testStepActionAgent,
                                     UiPreconditionActionAgent preconditionActionAgent,
                                     UiTestStepVerificationAgent testStepVerificationAgent,
                                     UiPreconditionVerificationAgent preconditionVerificationAgent,
                                     UiElementAliasRegistry uiElementAliasRegistry,
                                     VisualStateHolder visualState,
                                     OperatorPrompts operatorPrompts,
                                     LocatedElements locatedElements) {
        this.verificationTools = verificationTools;
        this.uiTestAgentConfig = uiTestAgentConfig;
        this.procedureKnowledgeCollectionService = procedureKnowledgeCollectionService;
        this.knowledgeService = knowledgeService;
        this.knowledgeIngestionService = knowledgeIngestionService;
        this.testStepActionAgent = testStepActionAgent;
        this.preconditionActionAgent = preconditionActionAgent;
        this.testStepVerificationAgent = testStepVerificationAgent;
        this.preconditionVerificationAgent = preconditionVerificationAgent;
        this.uiElementAliasRegistry = uiElementAliasRegistry;
        this.visualState = visualState;
        this.operatorPrompts = operatorPrompts;
        this.locatedElements = locatedElements;
        this.actionVerificationDelayMillis = uiTestAgentConfig.getActionVerificationDelayMillis();
        this.supervisedDecisions = new SupervisedDecisions(operatorPrompts, knowledgeService, knowledgeIngestionService,
                procedureKnowledgeCollectionService, visualState);
    }

    AtomicStepResult executeAtomicStep(ExecutionItem item, Procedure atomicStep,
                                       TestExecutionContext context,
                                       List<TestStepResult> testStepResults,
                                       List<PreconditionResult> preconditionResults,
                                       AtomicStepExecutionContext stepExecutionContext) {
        locatedElements.startNewStep();
        var relevantData = AncestorChainRenderer.resolveRelevantData(item, atomicStep, stepExecutionContext.ancestorChain());
        try {
            return switch (item) {
                case PreconditionItem preconditionItem -> {
                    var result = executeSinglePrecondition(context, preconditionItem, atomicStep, relevantData, stepExecutionContext);
                    preconditionResults.add(result);
                    yield result.success()
                            ? new AtomicStepResult.Success()
                            : new AtomicStepResult.VerificationFailure(atomicStep.description(),
                            result.errorMessage(), result.screenshot());
                }
                case TestStepItem testStepItem -> {
                    var testStep = testStepItem.testStep();
                    var stepResult = executeSingleTestStep(context, testStepItem, atomicStep, relevantData, stepExecutionContext);
                    testStepResults.add(stepResult);
                    yield switch (stepResult.executionStatus()) {
                        case SUCCESS -> new AtomicStepResult.Success();
                        case FAILURE -> new AtomicStepResult.VerificationFailure(testStep.stepDescription(),
                                stepResult.actualResult(), stepResult.screenshot());
                        case ERROR -> new AtomicStepResult.ExecutionError(stepResult.errorMessage(), null);
                    };
                }
            };
        } catch (RuntimeException e) {
            rethrowIfCancelled("The atomic step '%s'".formatted(atomicStep.description()), e);
            LOG.error("Unhandled exception during atomic step '{}': {}", atomicStep.description(), e.getMessage(), e);
            var errorScreenshot = captureScreen();
            visualState.set(new VisualState(errorScreenshot));
            switch (item) {
                case PreconditionItem ignored -> preconditionResults.add(
                        new PreconditionResult(atomicStep.description(), false, e.getMessage(), errorScreenshot, now(), now()));
                case TestStepItem(TestStep testStep) -> testStepResults.add(
                        new TestStepResult(testStep, TestStepResultStatus.ERROR, e.getMessage(), null, errorScreenshot, now(), now()));
            }
            return new AtomicStepResult.ExecutionError(e.getMessage(), e);
        }
    }

    UserDecisionOutcome executeAtomicStepWithRetryLoop(ExecutionItem item, Procedure atomicStep,
                                                       TestCase testCase,
                                                       TestExecutionContext context,
                                                       List<TestStepResult> testStepResults,
                                                       List<PreconditionResult> preconditionResults,
                                                       AtomicStepExecutionContext stepExecutionContext,
                                                       Function<Procedure, AtomicStepExecutionContext> contextFactory) {
        var itemContext = itemContext(item);
        // currentExecContext is rebuilt whenever atomicStep changes (e.g. after a supervised-mode atomic rerun),
        // ensuring the agent always sees the latest TARGETS relationship and element details.
        var currentExecContext = stepExecutionContext;
        var currentAtomicStep = atomicStep;

        // Step execution loop, automatically run only once; a rerun happens only if the user chooses to do so.
        while (true) {
            // Pre-execution user notification (supervised mode only)
            if (!uiTestAgentConfig.isFullyUnattended()) {
                var decision = operatorPrompts.confirmExecution(
                        currentAtomicStep.description(), ancestorDescriptions(currentExecContext), itemContext, true);
                if (decision.decision() == HALTED) {
                    LOG.info("User halted execution before step — prompting for next action");
                    var outcome = supervisedDecisions.askForNextAction(
                            "Execution is about to start but you chose to halt. What would you like to do?",
                            currentAtomicStep, item, false, Halt.BEFORE_EXECUTION, testCase);
                    switch (outcome) {
                        case UserDecisionOutcome.RerunAtomicProcedure(var procedure) -> {
                            currentAtomicStep = procedure;
                            currentExecContext = contextFactory.apply(procedure);
                            visualState.set(new VisualState(captureScreen()));
                        }
                        case UserDecisionOutcome.ContinueNextStep _, UserDecisionOutcome.TerminateExecution _,
                             UserDecisionOutcome.RerunTestStep _ -> {
                            return outcome;
                        }
                    }
                } else {
                    currentExecContext = contextFactory.apply(currentAtomicStep);
                    visualState.set(new VisualState(captureScreen()));
                }
            }

            // Track result list sizes before execution so a rerun can discard the failed attempt's result
            int testResultsSizeBefore = testStepResults.size();
            int preconditionResultsSizeBefore = preconditionResults.size();

            // Execution
            var result = executeAtomicStep(item, currentAtomicStep, context, testStepResults, preconditionResults, currentExecContext);

            // Handling result — short-circuit in unattended mode
            if (uiTestAgentConfig.isFullyUnattended()) {
                return result instanceof AtomicStepResult.Success ? new UserDecisionOutcome.ContinueNextStep()
                        : new UserDecisionOutcome.TerminateExecution();
            }

            // Post-execution user notification (supervised mode only)
            var outcome = supervisedDecisions.afterExecution(result, currentAtomicStep, currentExecContext, item, testCase);
            switch (outcome) {
                case UserDecisionOutcome.RerunAtomicProcedure(var procedure) -> {
                    // Discard this attempt's result so only the last rerun is recorded
                    testStepResults.subList(testResultsSizeBefore, testStepResults.size()).clear();
                    preconditionResults.subList(preconditionResultsSizeBefore, preconditionResults.size()).clear();
                    currentAtomicStep = procedure;
                    currentExecContext = contextFactory.apply(procedure);
                    visualState.set(new VisualState(captureScreen()));
                }
                case UserDecisionOutcome.ContinueNextStep _, UserDecisionOutcome.TerminateExecution _,
                     UserDecisionOutcome.RerunTestStep _ -> {
                    return outcome;
                }
            }
        }
    }

    PreconditionResult executeSinglePrecondition(TestExecutionContext context,
                                                   PreconditionItem item,
                                                   Procedure precondition,
                                                   String relevantData,
                                                   AtomicStepExecutionContext stepExecutionContext) {
        var executionStartTimestamp = now();
        LOG.info("Executing precondition: {}", precondition.description());
        var screenshot = captureScreen();
        visualState.set(new VisualState(screenshot));
        var preconditionOperationResult = preconditionActionAgent.executeAndGetResult(
                () -> {
                    String userMessage = preconditionExecutionMessage(context, item, precondition, relevantData,
                            uiElementAliasRegistry.aliasFor(stepExecutionContext.uiElementId()), stepExecutionContext);
                    return preconditionActionAgent.execute(userMessageContents(userMessage),
                            preconditionActionAgent.getImageContentCreator(uiTestAgentConfig).createImageContent(screenshot));
                });

        if (!preconditionOperationResult.isSuccess()) {
            var errorMessage = "Failure while executing precondition '%s'. Root cause: %s"
                    .formatted(precondition.description(), preconditionOperationResult.getMessage());
            return new PreconditionResult(precondition.description(), false, errorMessage, captureScreen(),
                    executionStartTimestamp, now());
        }
        var preconditionPayload = preconditionOperationResult.getResultPayload();
        if (preconditionPayload != null && !preconditionPayload.executionSuccess()) {
            var errorMessage = "Precondition '%s' execution reported failure. Root cause: %s"
                    .formatted(precondition.description(), preconditionPayload.message());
            LOG.warn("{}", errorMessage);
            return new PreconditionResult(precondition.description(), false, errorMessage, captureScreen(),
                    executionStartTimestamp, now());
        }
        if (preconditionPayload != null && isNotBlank(preconditionPayload.message())) {
            LOG.info("Precondition agent note: {}", preconditionPayload.message());
        }
        LOG.info("Precondition execution complete.");

        long actionDurationMs = between(executionStartTimestamp, now()).toMillis();
        LOG.info("Verifying if precondition was successfully executed.");
        var verificationResult = verificationTools.verifyPrecondition(
                precondition.description(), context, visualState, preconditionVerificationAgent, relevantData,
                AncestorChainRenderer.renderForVerification(stepExecutionContext.ancestorChain(), item, precondition.additionalInfo()));

        if (verificationResult == null) {
            var errorMessage = "Precondition verification failed. Got no verification result from the model.";
            return new PreconditionResult(precondition.description(), false, errorMessage,
                    visualState.get().screenshot(), executionStartTimestamp, now());
        }
        if (!verificationResult.success()) {
            var errorMessage = "Precondition verification failed. %s".formatted(verificationResult.message());
            notifyVerificationFailure(precondition.description(), verificationResult.message(), visualState.get().screenshot());
            return new PreconditionResult(precondition.description(), false, errorMessage,
                    visualState.get().screenshot(), executionStartTimestamp, now());
        }
        LOG.info("Precondition '{}' is met.", precondition.description());
        stepExecutionContext.timingRecorder().record(precondition.id(), actionDurationMs, 0);
        return new PreconditionResult(precondition.description(), true, null, null, executionStartTimestamp, now());
    }

    TestStepResult executeSingleTestStep(TestExecutionContext context, TestStepItem item, Procedure atomic,
                                           String testDataString, AtomicStepExecutionContext stepExecutionContext) {
        var testStep = item.testStep();
        var actionInstruction = atomic.description();
        try {
            var executionStartTimestamp = now();
            LOG.info("Executing test step: {}", actionInstruction);
            var screenshot = captureScreen();
            visualState.set(new VisualState(screenshot));
            var actionResult = ((UiOperationExecutionResult<EmptyExecutionResult>) testStepActionAgent.executeAndGetResult(() -> {
                String userMessage = testStepActionMessage(context, item, atomic, testDataString,
                        uiElementAliasRegistry.aliasFor(stepExecutionContext.uiElementId()), stepExecutionContext);
                return testStepActionAgent.execute(userMessageContents(userMessage),
                        testStepActionAgent.getImageContentCreator(uiTestAgentConfig).createImageContent(screenshot));
            }));

            if (!actionResult.isSuccess()) {
                var message = "There was an error while executing test step action '%s': %s"
                        .formatted(actionInstruction, actionResult.getMessage());
                LOG.warn("Test step failed: {}", message);
                return new TestStepResult(testStep, TestStepResultStatus.ERROR, message, null, captureScreen(),
                        executionStartTimestamp, now());
            }
            var actionPayload = actionResult.getResultPayload();
            if (actionPayload != null && !actionPayload.executionSuccess()) {
                var failureMessage = "Test step action '%s' reported failure. Root cause: %s"
                        .formatted(actionInstruction, actionPayload.message());
                LOG.warn("{}", failureMessage);
                return new TestStepResult(testStep, TestStepResultStatus.ERROR, failureMessage, null, captureScreen(),
                        executionStartTimestamp, now());
            }
            if (actionPayload != null && isNotBlank(actionPayload.message())) {
                LOG.info("Action agent note: {}", actionPayload.message());
            }
            LOG.info("Action execution complete.");
            long actionDurationMs = between(executionStartTimestamp, now()).toMillis();

            var verificationInstruction =
                    stepExecutionContext.effectiveExpectedResults() != null ? stepExecutionContext.effectiveExpectedResults().trim() : "";

            boolean verificationNeeded = isNotBlank(verificationInstruction)
                    && !verificationInstruction.equalsIgnoreCase("null");

            if (verificationNeeded) {
                return verifyTestStep(context, item, atomic, actionInstruction, testDataString, screenshot,
                        executionStartTimestamp, actionDurationMs, stepExecutionContext);
            } else {
                stepExecutionContext.timingRecorder().record(atomic.id(), actionDurationMs, 0);
                return new TestStepResult(testStep, SUCCESS, null, NO_VERIFICATION_REQUIRED, null,
                        executionStartTimestamp, now());
            }
        } catch (ElementLocationException e) {
            throw e;
        } catch (Exception e) {
            rethrowIfCancelled("The test step '%s'".formatted(testStep.stepDescription()), e);
            LOG.error("Unexpected error while executing the test step: '{}'", testStep.stepDescription(), e);
            var message = e.getMessage();
            LOG.warn("Got error while executing test step: {}", message);
            return new TestStepResult(testStep, TestStepResultStatus.ERROR, message, null, captureScreen(), now(),
                    now());
        }
    }

    private TestStepResult verifyTestStep(TestExecutionContext context, TestStepItem item, Procedure atomic,
                                            String actionInstruction, String testDataString,
                                            BufferedImage beforeActionScreenshot,
                                            Instant executionStartTimestamp, long actionDurationMs,
                                            AtomicStepExecutionContext stepExecutionContext) {
        String verificationInstruction =
                stepExecutionContext.effectiveExpectedResults() != null ? stepExecutionContext.effectiveExpectedResults().trim() : "";
        LOG.info("Verifying that '{}'", verificationInstruction);

        long delayMs = TimingProfile.computeDelay(
                stepExecutionContext.timingProfile(), uiTestAgentConfig.getTimingVerificationMinDelayMs(), actionVerificationDelayMillis
        );
        LOG.debug("Verification delay for '{}': {}ms ({})", atomic.description(), delayMs,
                stepExecutionContext.timingProfile() != null ? "profile-driven" : "fallback default");
        sleepMillis(delayMs);

        var verificationResult = verificationTools.verifyTestStep(
                verificationInstruction, actionInstruction, testDataString, context, visualState, beforeActionScreenshot,
                testStepVerificationAgent,
                AncestorChainRenderer.renderForVerification(stepExecutionContext.ancestorChain(), item, atomic.additionalInfo()));

        var testStep = item.testStep();
        if (verificationResult == null) {
            var message = "No verification result returned.";
            LOG.warn("Something went wrong. {}", message);
            return new TestStepResult(testStep, ERROR, message, null, visualState.get().screenshot(), executionStartTimestamp,
                    now());
        }

        if (!verificationResult.success()) {
            var generalMessage = ("Verification failed. %s".formatted(verificationResult.message())).trim();
            LOG.warn("Interrupting test case execution because the verification failed. {}", verificationResult.message());
            notifyVerificationFailure(verificationInstruction, verificationResult.message(), visualState.get().screenshot());
            return new TestStepResult(testStep, TestStepResultStatus.FAILURE, generalMessage,
                    verificationResult.message(), visualState.get().screenshot(), executionStartTimestamp, now());
        } else {
            LOG.info("Verification succeeded.");
            stepExecutionContext.timingRecorder().record(atomic.id(), actionDurationMs, delayMs);
            return new TestStepResult(testStep, SUCCESS, null, verificationResult.message(), null,
                    executionStartTimestamp, now());
        }
    }

    /**
     * Surfaces the standard supervised-mode failure dialog for a decomposition error (composite procedure with no children).
     * Maps the user's choice to a {@link UserDecisionOutcome} so the caller can decide the next {@code ExecutionFlow}.
     */
    UserDecisionOutcome handleDecompositionFailureInSupervisedMode(String message, Procedure procedure,
                                                                   ExecutionItem item, TestCase testCase) {
        var outcome = supervisedDecisions.askForNextAction(message, procedure, item, false, Halt.NONE, testCase);
        // An atomic rerun is never offered for a decomposition failure; rerunning the whole step is the safe mapping
        return outcome instanceof UserDecisionOutcome.RerunAtomicProcedure
                ? new UserDecisionOutcome.RerunTestStep(null)
                : outcome;
    }

    UserDecisionOutcome handleUnsatisfiedPrerequisitesInSupervisedMode(String message, Procedure atomicStep,
                                                                       ExecutionItem item, TestCase testCase) {
        return supervisedDecisions.askForNextAction(message, atomicStep, item, true, Halt.NONE, testCase);
    }

    private void notifyVerificationFailure(String description, String failureMessage, BufferedImage screenshot) {
        if (!uiTestAgentConfig.isFullyUnattended()) {
            operatorPrompts.showVerificationFailure(description, failureMessage, screenshot);
        } else {
            LOG.warn("Verification failed: {} — {}", description, failureMessage);
        }
    }

    sealed interface AtomicStepResult {
        record Success() implements AtomicStepResult {
        }

        record VerificationFailure(String description, String reason, BufferedImage screenshot)
                implements AtomicStepResult {
        }

        record ExecutionError(String details, Throwable cause) implements AtomicStepResult {
        }
    }

    /**
     * Outcome of a supervised user decision around an atomic step. Every rerun outcome refetches the procedure
     * from the DB before rerunning it — in-memory {@code Procedure} instances are never reused for a rerun.
     */
    sealed interface UserDecisionOutcome {
        record ContinueNextStep() implements UserDecisionOutcome {
        }

        record TerminateExecution() implements UserDecisionOutcome {
        }

        /**
         * The atomic procedure must be re-executed. Produced only inside the step retry loop, which refetches
         * the procedure first and carries the fresh instance here.
         */
        record RerunAtomicProcedure(Procedure procedure) implements UserDecisionOutcome {
        }

        /**
         * The whole test step must be rerun from its first atomic step, abandoning any composite scopes. A non-null {@code
         * replacementProcedureId} names a procedure created in the same dialog session to rerun instead of the current root.
         */
        record RerunTestStep(@Nullable UUID replacementProcedureId) implements UserDecisionOutcome {
        }
    }

    /**
     * Everything the execution of one atomic step needs beyond the step itself. {@code ancestorChain} lists the composites the step
     * was decomposed from, outermost first, and is empty for a step executed on its own.
     */
    record AtomicStepExecutionContext(
            @Nullable TimingProfile timingProfile,
            TimingRecorder timingRecorder,
            List<String> failureHints,
            String uiElementId,
            String effectiveExpectedResults,
            @Nullable UiElement targetElement,
            @Nullable ElementLocationHistory locationHistory,
            List<Procedure> ancestorChain
    ) {
        public AtomicStepExecutionContext {
            ancestorChain = List.copyOf(ancestorChain);
        }
    }

    @FunctionalInterface
    interface TimingRecorder {
        void record(UUID procedureId, long executionMs, long verificationDelayMs);
    }
}