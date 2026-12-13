// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.TestCase;
import org.quaia.knowledge_graph.StepExecutionOrchestrator.AtomicStepExecutionContext;
import org.quaia.knowledge_graph.StepExecutionOrchestrator.AtomicStepResult;
import org.quaia.knowledge_graph.StepExecutionOrchestrator.UserDecisionOutcome;
import org.quaia.knowledge_graph.execution.ExecutionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.PreconditionItem;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.service.KnowledgeIngestionService;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.model.VisualStateHolder;
import org.quaia.model.VisualStateHolder.VisualState;
import org.quaia.panel.OperatorPrompts;
import org.quaia.panel.OperatorPrompts.ExecutionItemContext;
import org.quaia.panel.OperatorPrompts.PopupType;
import org.quaia.panel.OperatorPrompts.RerunOptions;
import org.quaia.panel.OperatorPrompts.RerunOptions.Halt;

import java.util.List;
import java.util.UUID;

import static org.quaia.panel.OperatorPrompts.ProcedureExecutionConfirmationResult.Decision.HALTED;
import static org.quaia.utils.UiCommonUtils.captureScreen;

/** Asks the operator how a supervised run goes on around an atomic step, persisting the procedures edited or created meanwhile. */
final class SupervisedDecisions {
    private static final Logger LOG = LoggerFactory.getLogger(SupervisedDecisions.class);

    private final OperatorPrompts operatorPrompts;
    private final KnowledgeService knowledgeService;
    private final KnowledgeIngestionService knowledgeIngestionService;
    private final ProcedureKnowledgeCollectionService procedureKnowledgeCollectionService;
    private final VisualStateHolder visualState;

    SupervisedDecisions(OperatorPrompts operatorPrompts, KnowledgeService knowledgeService,
                        KnowledgeIngestionService knowledgeIngestionService,
                        ProcedureKnowledgeCollectionService procedureKnowledgeCollectionService, VisualStateHolder visualState) {
        this.operatorPrompts = operatorPrompts;
        this.knowledgeService = knowledgeService;
        this.knowledgeIngestionService = knowledgeIngestionService;
        this.procedureKnowledgeCollectionService = procedureKnowledgeCollectionService;
        this.visualState = visualState;
    }

    static List<String> ancestorDescriptions(AtomicStepExecutionContext stepExecutionContext) {
        return stepExecutionContext.ancestorChain().stream().map(Procedure::description).toList();
    }

    static ExecutionItemContext itemContext(ExecutionItem item) {
        return new ExecutionItemContext(item.getDescription(), item.getTestData(), item instanceof PreconditionItem);
    }

    /**
     * Shows the post-execution confirmation for a successful step (Proceed continues to the next step) or asks for the next action
     * on failures and halts.
     */
    UserDecisionOutcome afterExecution(AtomicStepResult result, Procedure atomicStep, AtomicStepExecutionContext stepExecutionContext,
                                       ExecutionItem item, TestCase testCase) {
        return switch (result) {
            case AtomicStepResult.Success _ -> {
                var decision = operatorPrompts.confirmExecution(
                        atomicStep.description(), ancestorDescriptions(stepExecutionContext), itemContext(item), false);
                if (decision.decision() != HALTED) {
                    yield new UserDecisionOutcome.ContinueNextStep();
                }
                LOG.info("User halted execution after success — prompting for next action");
                yield askForNextAction("Execution succeeded but you chose to halt. What would you like to do?",
                        atomicStep, item, true, Halt.AFTER_SUCCESS, testCase);
            }
            case AtomicStepResult.VerificationFailure f -> askForNextAction(
                    "Verification failed for '%s': %s".formatted(f.description(), f.reason()),
                    atomicStep, item, true, Halt.NONE, testCase);
            case AtomicStepResult.ExecutionError error -> {
                var errorMessage = error.details();
                var errorScreenshot = captureScreen();
                visualState.set(new VisualState(errorScreenshot));
                operatorPrompts.showMessage("Error During Execution", errorMessage, errorScreenshot, PopupType.ERROR);
                yield askForNextAction(errorMessage, atomicStep, item, true, Halt.NONE, testCase);
            }
        };
    }

    /**
     * Asks the user for the next action after a failure or halt in rerun mode, persisting dialog edits and reopening the dialog
     * until an explicit rerun or proceed, which refetches the procedure first, a continue after a halt, or terminate.
     */
    UserDecisionOutcome askForNextAction(String message, Procedure atomicStep, ExecutionItem item, boolean atomicRerunAvailable,
                                         Halt halt, TestCase testCase) {
        var testData = item.getTestData();
        var expectedResults = item.getExpectedResults();
        boolean isPreconditionItem = item instanceof PreconditionItem;
        var itemContext = itemContext(item);
        // A procedure created in this dialog session replaces the current root when the whole test step is rerun
        @Nullable UUID createdProcedureId = null;
        while (true) {
            var selectionOpt = operatorPrompts.chooseNextAction(message, atomicStep.description(), knowledgeService,
                    new RerunOptions(isPreconditionItem, atomicRerunAvailable, halt));

            if (selectionOpt.isEmpty()) {
                LOG.info("User closed the dialog — terminating execution");
                return new UserDecisionOutcome.TerminateExecution();
            }

            var selection = selectionOpt.get();
            switch (selection.action()) {
                case CONTINUE -> {
                    LOG.info("User chose to continue with the next step after '{}'", atomicStep.description());
                    return new UserDecisionOutcome.ContinueNextStep();
                }
                case RERUN_ATOMIC_PROCEDURE, PROCEED -> {
                    LOG.info("User chose {} for the atomic procedure '{}'", selection.action(), atomicStep.description());
                    var refetched = knowledgeService.findById(atomicStep.id()).filter(Procedure::isAtomic);
                    if (refetched.isPresent()) {
                        return new UserDecisionOutcome.RerunAtomicProcedure(refetched.get());
                    }
                    operatorPrompts.showMessage("Atomic Procedure Not Available",
                            "Procedure '%s' is no longer atomic or has been deleted. The whole test step will be rerun instead."
                                    .formatted(atomicStep.description()), null, PopupType.WARNING);
                    return new UserDecisionOutcome.RerunTestStep(createdProcedureId);
                }
                case RERUN_TEST_STEP -> {
                    LOG.info("User chose to rerun the whole test step for '{}'", atomicStep.description());
                    return new UserDecisionOutcome.RerunTestStep(createdProcedureId);
                }
                case BROWSE -> {
                    LOG.info("User chose to edit procedure '{}'", atomicStep.description());
                    var editResult = procedureKnowledgeCollectionService.triggerEditProcedureFlow(
                            selection.selectedProcedure(), testData, expectedResults,
                            itemContext, testCase);
                    if (editResult.isSaved()) {
                        knowledgeIngestionService.update(editResult.savedProcedureId().get(), editResult.updatedNode().get());
                        knowledgeService.onKnowledgeIngested();
                    }
                    // Saved or cancelled — the dialog is reopened for an explicit next action
                }
                case CREATE -> {
                    LOG.info("User chose to create a new procedure for '{}'", atomicStep.description());
                    var creationResult = procedureKnowledgeCollectionService.triggerNewProcedureFlow(item.getDescription(),
                            testData, expectedResults, isPreconditionItem, testCase);
                    if (creationResult.isPresent()) {
                        createdProcedureId = knowledgeIngestionService.ingest(creationResult.get());
                        knowledgeService.onKnowledgeIngested();
                        LOG.info("New procedure created and ingested for '{}'", atomicStep.description());
                    }
                    // Created or cancelled — the dialog is reopened for an explicit next action
                }
                // RETRY is never offered in rerun mode; CANCEL means the dialog was closed
                case RETRY, CANCEL -> {
                    return new UserDecisionOutcome.TerminateExecution();
                }
            }
        }
    }
}
