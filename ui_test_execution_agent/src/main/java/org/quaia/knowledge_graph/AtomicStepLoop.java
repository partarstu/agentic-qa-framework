// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.jetbrains.annotations.Nullable;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.dto.panel.PanelEvent.ProcedureOutcome;
import org.quaia.knowledge_graph.StepExecutionOrchestrator.AtomicStepExecutionContext;
import org.quaia.knowledge_graph.StepExecutionOrchestrator.UserDecisionOutcome;
import org.quaia.knowledge_graph.execution.ExecutionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.PreconditionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.TestStepItem;
import org.quaia.knowledge_graph.execution.ExecutionQueue;
import org.quaia.knowledge_graph.execution.NextAtomicPrefetchCoordinator;
import org.quaia.knowledge_graph.execution.NextAtomicPrefetchCoordinator.PrefetchedAtomicContext;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly.Kind;
import org.quaia.knowledge_graph.model.node.FailureContext;
import org.quaia.knowledge_graph.model.node.PhraseEmbedding;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.knowledge_graph.model.node.UiElement.ElementLocationHistory;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository.UnsatisfiedPrerequisite;
import org.quaia.knowledge_graph.repository.UiElementRepository;
import org.quaia.knowledge_graph.service.AsyncExecutionPersistenceService;
import org.quaia.knowledge_graph.service.ExecutionStateTracker;
import org.quaia.knowledge_graph.service.ExecutionStateTracker.ClosingComposite;
import org.quaia.knowledge_graph.service.ExecutionStateTracker.ExecutionStateSnapshot;
import org.quaia.knowledge_graph.service.FailureContextService;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.knowledge_graph.service.KnowledgeServicesBeanFactory.ElementLocationHistoryLookup;
import org.quaia.knowledge_graph.service.SatisfiesEdgeService;
import org.quaia.knowledge_graph.service.UiElementCache;
import org.quaia.panel.OperatorPrompts;
import org.quaia.panel.RunObserver;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static java.time.Instant.now;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;
import static org.quaia.knowledge_graph.ExecutionResultHelper.failedPreconditionResult;
import static org.quaia.knowledge_graph.ExecutionResultHelper.unsuccessfulStepResult;
import static org.quaia.panel.OperatorPrompts.PopupType.INFO;
import static org.quaia.panel.OperatorPrompts.PopupType.WARNING;

/** Executes a resolved procedure depth first, every atomic step through the retry loop of the step execution orchestrator. */
@UiAgentRequestScope
public final class AtomicStepLoop {
    private static final Logger LOG = LoggerFactory.getLogger(AtomicStepLoop.class);

    private final KnowledgeService knowledgeService;
    private final SatisfiesEdgeService satisfiesEdgeService;
    private final StepExecutionOrchestrator stepExecutionOrchestrator;
    private final ProcedureOutline procedureOutline;
    private final UiElementCache uiElementCache;
    private final UiElementRepository uiElementRepository;
    private final ElementLocationHistoryLookup elementLocationHistoryLookup;
    private final FailureContextService failureContextService;
    private final AsyncExecutionPersistenceService asyncExecutionPersistenceService;
    private final OperatorPrompts operatorPrompts;
    private final RunObserver runObserver;
    private final UiTestAgentConfig uiTestAgentConfig;

    public AtomicStepLoop(KnowledgeService knowledgeService,
                          SatisfiesEdgeService satisfiesEdgeService,
                          StepExecutionOrchestrator stepExecutionOrchestrator,
                          ProcedureOutline procedureOutline,
                          UiElementCache uiElementCache,
                          UiElementRepository uiElementRepository,
                          ElementLocationHistoryLookup elementLocationHistoryLookup,
                          FailureContextService failureContextService,
                          AsyncExecutionPersistenceService asyncExecutionPersistenceService,
                          OperatorPrompts operatorPrompts,
                          RunObserver runObserver,
                          UiTestAgentConfig uiTestAgentConfig) {
        this.knowledgeService = knowledgeService;
        this.satisfiesEdgeService = satisfiesEdgeService;
        this.stepExecutionOrchestrator = stepExecutionOrchestrator;
        this.procedureOutline = procedureOutline;
        this.uiElementCache = uiElementCache;
        this.uiElementRepository = uiElementRepository;
        this.elementLocationHistoryLookup = elementLocationHistoryLookup;
        this.failureContextService = failureContextService;
        this.asyncExecutionPersistenceService = asyncExecutionPersistenceService;
        this.operatorPrompts = operatorPrompts;
        this.runObserver = runObserver;
        this.uiTestAgentConfig = uiTestAgentConfig;
    }

    NextAtomicPrefetchCoordinator newPrefetchCoordinator() {
        return new NextAtomicPrefetchCoordinator(uiTestAgentConfig.getExecutionMode(), knowledgeService, satisfiesEdgeService,
                uiElementCache, uiElementRepository, elementLocationHistoryLookup, failureContextService);
    }

    /** Executes the attempt's root procedure, adding the result of every executed atomic step to the given lists. */
    Outcome execute(Attempt attempt, List<TestStepResult> testStepResults, List<PreconditionResult> preconditionResults) {
        return new Walk(attempt, testStepResults, preconditionResults).execute(attempt.rootProcedure(), List.of(), List.of(), 0);
    }

    /**
     * Computes the expected results an atomic step of the test step is verified against: the test step's for its only atomic step,
     * the step's own for a non-last one and both for the last one.
     */
    private static @NonNull String computeEffectiveExpectedResults(TestStep testStep, Procedure atomicStep, boolean isSingle,
                                                                   boolean isLast) {
        String testStepExpected = testStep.expectedResults() != null ? testStep.expectedResults() : "";
        String atomicExpected = atomicStep.expectedResults() != null ? atomicStep.expectedResults() : "";
        if (isSingle) {
            return testStepExpected;
        } else if (isLast) {
            return atomicExpected.isBlank()
                    ? testStepExpected
                    : testStepExpected.isBlank() ? atomicExpected : atomicExpected + "\n" + testStepExpected;
        } else {
            return atomicExpected;
        }
    }

    private static String lastFailureMessage(Procedure atomicStep, List<TestStepResult> testStepResults,
                                             List<PreconditionResult> preconditionResults) {
        var defaultMessage = "Unknown failure in procedure %s".formatted(atomicStep.description());
        if (!testStepResults.isEmpty()) {
            var lastStep = testStepResults.getLast();
            if (lastStep.executionStatus() != SUCCESS) {
                String error = lastStep.errorMessage();
                return (error != null && !error.isBlank()) ? error : defaultMessage;
            }
        } else if (!preconditionResults.isEmpty()) {
            var lastPre = preconditionResults.getLast();
            if (!lastPre.success()) {
                String error = lastPre.errorMessage();
                return (error != null && !error.isBlank()) ? error : defaultMessage;
            }
        }
        return defaultMessage;
    }

    /** One execution of a root procedure for an execution item; a whole-step rerun starts a new one. */
    record Attempt(ExecutionItem item, TestCase testCase, TestExecutionContext context, ExecutionStateTracker stateTracker,
                   Procedure rootProcedure, List<Procedure> atomicSteps, NextAtomicPrefetchCoordinator prefetchCoordinator,
                   ExecutionQueue queue) {
        Attempt {
            atomicSteps = List.copyOf(atomicSteps);
        }

        boolean isSingle() {
            return atomicSteps.size() == 1;
        }
    }

    sealed interface Outcome {
        record Completed() implements Outcome {
        }

        record Skipped() implements Outcome {
        }

        record Terminate() implements Outcome {
        }

        /**
         * The whole test step must be rerun from its first atomic step. A non-null {@code replacementProcedureId} names a
         * procedure created in the same dialog session to rerun instead of the current root.
         */
        record RerunTestStep(@Nullable UUID replacementProcedureId) implements Outcome {
        }
    }

    /** The depth-first walk of one attempt, which counts the atomic steps it reaches and collects their results. */
    private final class Walk {
        private final Attempt attempt;
        private final List<TestStepResult> testStepResults;
        private final List<PreconditionResult> preconditionResults;
        private int atomicStepsReached;

        private Walk(Attempt attempt, List<TestStepResult> testStepResults, List<PreconditionResult> preconditionResults) {
            this.attempt = attempt;
            this.testStepResults = testStepResults;
            this.preconditionResults = preconditionResults;
        }

        private Outcome execute(Procedure procedure, List<Procedure> ancestorChain, List<ClosingComposite> closingComposites, int depth) {
            String indent = "  ".repeat(depth);
            runObserver.procedureStarted(procedure.id());
            if (procedure.isAtomic()) {
                int atomicStepCount = attempt.atomicSteps().size();
                LOG.info("{}→ Executing atomic: '{}' ({}/{})", indent, procedure.description(), atomicStepsReached + 1, atomicStepCount);
                int index = atomicStepsReached++;
                var outcome = executeAtomicLeaf(procedure, ancestorChain, closingComposites, index == atomicStepCount - 1, index);
                return finished(procedure, outcome);
            }
            LOG.info("{}→ Entering composite: '{}'", indent, procedure.description());
            var stateTracker = attempt.stateTracker();
            stateTracker.enterCompositeScope(procedure);
            Supplier<List<PhraseEmbedding>> compositeEffects = procedureOutline.effectsOf(procedure);
            var closingComposite = new ClosingComposite(compositeEffects,
                    visibleEffectIds -> satisfiesEdgeService.findNegatedEffectNodeIds(procedure, visibleEffectIds));
            var children = procedureOutline.childrenOf(procedure);
            var childAncestorChain = Stream.concat(ancestorChain.stream(), Stream.of(procedure)).toList();
            // This composite closes right after its last child, so it joins the closes that follow that child, innermost first
            var lastChildClosingComposites = Stream.concat(Stream.of(closingComposite), closingComposites.stream()).toList();
            for (int childIndex = 0; childIndex < children.size(); childIndex++) {
                var childClosingComposites = childIndex == children.size() - 1
                        ? lastChildClosingComposites
                        : List.<ClosingComposite>of();
                var outcome = execute(children.get(childIndex), childAncestorChain, childClosingComposites, depth + 1);
                // A whole-step rerun abandons the composite scopes just like a termination — the rerun
                // re-decomposes and starts again from the first atomic step.
                if (outcome instanceof Outcome.Terminate || outcome instanceof Outcome.RerunTestStep) {
                    stateTracker.abandonCompositeScope();
                    LOG.info("{}← Abandoned composite scope: '{}'", indent, procedure.description());
                    return finished(procedure, outcome);
                }
                // COMPLETED and SKIPPED both continue to the next sibling
            }
            var graphEffects = compositeEffects.get();
            // Resolved against every visible effect: the ones of the closing frame are dropped with it anyway
            var negatedEffectIds = closingComposite.negatedEffectIds().apply(stateTracker.getEffectNodeIds());
            stateTracker.closeCompositeScope(graphEffects, negatedEffectIds);
            LOG.info("{}← Closed composite: '{}' ({} effects promoted)", indent, procedure.description(), graphEffects.size());
            return finished(procedure, new Outcome.Completed());
        }

        private Outcome executeAtomicLeaf(Procedure atomicStep, List<Procedure> ancestorChain, List<ClosingComposite> closingComposites,
                                          boolean isLast, int currentIndex) {
            var item = attempt.item();
            var stateTracker = attempt.stateTracker();
            var prefetchCoordinator = attempt.prefetchCoordinator();
            // Consume the prefetch scheduled during the previous atomic's execution (single-use).
            // Retries always fall back to the synchronous contextFactory.
            Optional<PrefetchedAtomicContext> prefetchedOpt = prefetchCoordinator.takeIfValid(atomicStep, item);

            List<UnsatisfiedPrerequisite> missing = prefetchedOpt
                    .map(PrefetchedAtomicContext::unsatisfiedPrerequisites)
                    .orElseGet(() -> satisfiesEdgeService.findUnsatisfiedPrerequisites(
                            atomicStep.id(), stateTracker.getEffectNodeIds()));
            if (!missing.isEmpty()) {
                return handleUnsatisfiedPrerequisites(atomicStep, missing, ancestorChain, closingComposites, isLast, currentIndex);
            }

            List<PhraseEmbedding> declaredEffects = prefetchedOpt
                    .map(PrefetchedAtomicContext::declaredEffects)
                    .orElseGet(() -> knowledgeService.findEffectsForProcedure(atomicStep.id()));

            var atomicSteps = attempt.atomicSteps();
            Procedure nextAtomicInDecomposition = (currentIndex + 1 < atomicSteps.size()) ? atomicSteps.get(currentIndex + 1) : null;
            ExecutionItem nextQueueItem = attempt.queue().peek();

            // Resolved against the state before execution, which the atomic's negations apply to, and reused after its success
            var negatedEffectIds = satisfiesEdgeService.findNegatedEffectNodeIds(atomicStep, stateTracker.getEffectNodeIds());
            Supplier<ExecutionStateSnapshot> predictedSnapshot = stateTracker.projectedSnapshot(declaredEffects, negatedEffectIds,
                    closingComposites);

            asyncExecutionPersistenceService.persistSatisfiesEdges(atomicStep.id());

            AtomicStepExecutionContext execContext = prefetchedOpt
                    .map(ctx -> buildExecContextFromPrefetch(ctx, atomicStep, isLast, ancestorChain))
                    .orElseGet(() -> buildExecContext(atomicStep, isLast, ancestorChain));
            Function<Procedure, AtomicStepExecutionContext> contextFactory = p -> buildExecContext(p, isLast, ancestorChain);

            prefetchCoordinator.scheduleSuccessPathPrefetch(atomicStep, item, nextAtomicInDecomposition, nextQueueItem, predictedSnapshot);

            var loopOutcome = stepExecutionOrchestrator.executeAtomicStepWithRetryLoop(item, atomicStep,
                    attempt.testCase(), attempt.context(),
                    testStepResults, preconditionResults,
                    execContext, contextFactory);

            return switch (loopOutcome) {
                case UserDecisionOutcome.ContinueNextStep _ -> {
                    stateTracker.removeEffects(negatedEffectIds);
                    stateTracker.addEffects(declaredEffects);
                    stateTracker.addExecutedAtomicProcedure(atomicStep);
                    yield new Outcome.Completed();
                }
                // An atomic rerun never escapes the retry loop — it re-executes there; stopping is the safe fallback
                case UserDecisionOutcome.RerunAtomicProcedure _, UserDecisionOutcome.TerminateExecution _ -> {
                    LOG.error("Terminating execution after failure of atomic procedure '{}'", atomicStep.description());
                    asyncExecutionPersistenceService.recordAnomaly(Kind.STEP_FAILED, atomicStep.id(),
                            lastFailureMessage(atomicStep, testStepResults, preconditionResults));
                    captureFailureContext(atomicStep);
                    prefetchCoordinator.invalidate("atomic procedure failed");
                    yield new Outcome.Terminate();
                }
                case UserDecisionOutcome.RerunTestStep(var replacementProcedureId) -> {
                    LOG.info("Atomic step '{}' requested a rerun of the whole test step", atomicStep.description());
                    prefetchCoordinator.invalidate("test step rerun");
                    yield new Outcome.RerunTestStep(replacementProcedureId);
                }
            };
        }

        private Outcome handleUnsatisfiedPrerequisites(Procedure atomicStep, List<UnsatisfiedPrerequisite> missing,
                                                       List<Procedure> ancestorChain, List<ClosingComposite> closingComposites,
                                                       boolean isLast, int currentIndex) {
            var item = attempt.item();
            var reason = "prerequisites not satisfied: %s".formatted(missing);
            if (atomicStep.optional()) {
                LOG.debug("Optional atomic step '{}' skipped — {}", atomicStep.description(), reason);
                if (!uiTestAgentConfig.isFullyUnattended()) {
                    operatorPrompts.showMessage("Optional Step Skipped",
                            "Optional step '%s' was skipped — %s".formatted(atomicStep.description(), reason),
                            null, INFO);
                }
                return new Outcome.Skipped();
            }
            var fullReason = "Atomic step '%s' skipped — %s".formatted(atomicStep.description(), reason);
            LOG.warn(fullReason);
            if (!uiTestAgentConfig.isFullyUnattended()) {
                operatorPrompts.showMessage("Prerequisites Not Satisfied", fullReason, null, WARNING);
                var outcome = stepExecutionOrchestrator.handleUnsatisfiedPrerequisitesInSupervisedMode(fullReason, atomicStep,
                        item, attempt.testCase());
                switch (outcome) {
                    // The refetched procedure goes through the prerequisite check again, e.g. after its prerequisites were edited
                    case UserDecisionOutcome.RerunAtomicProcedure(var refetched) -> {
                        return executeAtomicLeaf(refetched, ancestorChain, closingComposites, isLast, currentIndex);
                    }
                    case UserDecisionOutcome.RerunTestStep(var replacementProcedureId) -> {
                        attempt.prefetchCoordinator().invalidate("test step rerun");
                        return new Outcome.RerunTestStep(replacementProcedureId);
                    }
                    // Continuing is never offered by the next-action dialog, so both end in the failure recorded below
                    case UserDecisionOutcome.ContinueNextStep _, UserDecisionOutcome.TerminateExecution _ -> {
                    }
                }
            }
            asyncExecutionPersistenceService.recordAnomaly(Kind.STEP_FAILED, atomicStep.id(), fullReason);
            switch (item) {
                case TestStepItem(TestStep testStep) -> testStepResults.add(unsuccessfulStepResult(testStep, FAILURE, fullReason));
                case PreconditionItem _ -> preconditionResults.add(failedPreconditionResult(item.getDescription(), fullReason));
            }
            return new Outcome.Terminate();
        }

        private AtomicStepExecutionContext buildExecContext(Procedure atomicStep, boolean isLast, List<Procedure> ancestorChain) {
            String targetElementId = knowledgeService.findTargetedUiElementId(atomicStep.id())
                    .map(UUID::toString)
                    .orElse(null);
            UiElement targetElement = null;
            ElementLocationHistory locationHistory = null;
            if (targetElementId != null) {
                UUID elementUuid = UUID.fromString(targetElementId);
                targetElement = uiElementCache.get(elementUuid).orElse(null);
                locationHistory = elementLocationHistoryLookup.lookup(elementUuid).orElse(null);
            } else {
                LOG.debug("No target UI element linked to procedure '{}' — proceeding without element hint",
                        atomicStep.description());
            }
            return new AtomicStepExecutionContext(
                    atomicStep.timingProfile(),
                    asyncExecutionPersistenceService::updateTimingProfile,
                    failureContextService.findFailureHints(atomicStep.id()),
                    targetElementId,
                    effectiveExpectedResults(atomicStep, isLast),
                    targetElement,
                    locationHistory,
                    ancestorChain
            );
        }

        private AtomicStepExecutionContext buildExecContextFromPrefetch(PrefetchedAtomicContext ctx, Procedure atomicStep, boolean isLast,
                                                                        List<Procedure> ancestorChain) {
            return new AtomicStepExecutionContext(
                    atomicStep.timingProfile(),
                    asyncExecutionPersistenceService::updateTimingProfile,
                    ctx.failureHints(),
                    ctx.targetElementId(),
                    effectiveExpectedResults(atomicStep, isLast),
                    ctx.targetElement(),
                    ctx.locationHistory(),
                    ancestorChain
            );
        }

        private @Nullable String effectiveExpectedResults(Procedure atomicStep, boolean isLast) {
            if (!uiTestAgentConfig.isAtomicVerificationEnabled() && !isLast) {
                return null;
            }
            return attempt.item() instanceof TestStepItem(TestStep testStep)
                    ? computeEffectiveExpectedResults(testStep, atomicStep, attempt.isSingle(), isLast) : null;
        }

        private Outcome finished(Procedure procedure, Outcome outcome) {
            var procedureOutcome = switch (outcome) {
                case Outcome.Completed _ -> ProcedureOutcome.COMPLETED;
                case Outcome.Skipped _ -> ProcedureOutcome.SKIPPED;
                case Outcome.Terminate _ -> ProcedureOutcome.FAILED;
                case Outcome.RerunTestStep _ -> ProcedureOutcome.ABANDONED;
            };
            runObserver.procedureFinished(procedure.id(), procedureOutcome);
            return outcome;
        }

        private void captureFailureContext(Procedure atomicStep) {
            var preSelectedCategory = ErrorCategory.UNKNOWN;
            String preFilledSymptom = lastFailureMessage(atomicStep, testStepResults, preconditionResults);

            Optional<FailureContext> failureContext = uiTestAgentConfig.isFullyUnattended()
                    ? Optional.of(new FailureContext(UUID.randomUUID(), preFilledSymptom, preSelectedCategory, "", 1, now(),
                    FailureContext.Mode.UNATTENDED))
                    : operatorPrompts.captureFailureContext(preSelectedCategory, preFilledSymptom);

            failureContext.ifPresent(context -> {
                Procedure targetProcedure = uiTestAgentConfig.isAtomicVerificationEnabled() ? atomicStep : attempt.rootProcedure();
                asyncExecutionPersistenceService.captureFailureContext(targetProcedure.id(), context);
            });
        }
    }
}
