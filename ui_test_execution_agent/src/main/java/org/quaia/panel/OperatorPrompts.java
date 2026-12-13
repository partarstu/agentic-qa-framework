// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;
import org.quaia.knowledge_graph.service.KnowledgeIngestionService.IngestionNode;
import org.quaia.knowledge_graph.model.node.FailureContext;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.knowledge_graph.service.SatisfiesEdgeService;
import org.quaia.knowledge_graph.service.SimilarChildrenService;
import org.quaia.knowledge_graph.service.SuggestionService.SuggestionContext;
import org.quaia.knowledge_graph.service.SuggestionService;
import org.quaia.knowledge_graph.service.UiElementResolutionService;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Every interaction of a run with the operator; each method blocks the run until the operator answers or its default applies. */
public interface OperatorPrompts {

    /** Returns the 0-based index of the test step the run starts from, or a negative value when the operator aborts the run. */
    int selectStartingStep(@NotNull List<TestStep> testSteps);

    @NotNull ProcedureExecutionConfirmationResult confirmExecution(@NotNull String procedureDescription,
                                                                   @NotNull List<String> ancestorDescriptions,
                                                                   @NotNull ExecutionItemContext itemContext,
                                                                   boolean beforeExecution);

    /**
     * Asks how to resolve an execution item no procedure was found for, browsing candidates scored by {@code effectNodeIds} and
     * re-ranked by {@code recentParentIds}; empty when the operator terminates.
     */
    @NotNull Optional<UserSelectionResult> chooseProcedure(@NotNull String message, @NotNull String itemDescription,
                                                           @NotNull KnowledgeService knowledgeService,
                                                           @NotNull Set<UUID> effectNodeIds, @NotNull Set<UUID> recentParentIds,
                                                           boolean isPrecondition);

    /** Asks for the next action after a failure or halt, offering the reruns of {@code rerunOptions}; empty on termination. */
    @NotNull Optional<UserSelectionResult> chooseNextAction(@NotNull String message, @NotNull String itemDescription,
                                                            @NotNull KnowledgeService knowledgeService,
                                                            @NotNull RerunOptions rerunOptions);

    void showMessage(@NotNull String title, @NotNull String message, @Nullable BufferedImage screenshot, @NotNull PopupType type);

    void showVerificationFailure(@NotNull String verificationDescription, @NotNull String failureReason,
                                 @Nullable BufferedImage screenshot);

    /** Returns the operator's account of a failure, or empty when the operator dismissed it. */
    @NotNull Optional<FailureContext> captureFailureContext(@NotNull ErrorCategory preSelectedCategory, @NotNull String preFilledSymptom);

    /**
     * Opens the procedure editor for a new procedure, pre-filled with AI suggestions, whose prerequisites may be picked from {@code
     * precedingEffects}; empty when the operator cancels.
     */
    @NotNull Optional<IngestionNode> createProcedure(@NotNull ProcedureEditorSession session, @NotNull List<String> precedingEffects);

    /** Opens the procedure editor for a persisted procedure, from which the operator may move up to edit one of its parents. */
    @NotNull ProcedureDialogOutcome editProcedure(@NotNull ProcedureEditorSession session, @NotNull Procedure procedure,
                                                  @NotNull Supplier<List<String>> precedingEffects);

    /** Shows what the agent is doing, e.g. while a tool works, without asking anything. */
    void showStatus(@NotNull String message);

    void clearStatus();

    /**
     * Context about the currently executed test step or precondition, shown read-only in the procedure editor header
     * so the user always knows what needs to be executed while editing or creating a procedure.
     */
    record ExecutionItemContext(String description, List<String> testData, boolean isPrecondition) {

        public boolean hasTestData() {
            return testData != null && testData.stream().anyMatch(s -> s != null && !s.isBlank());
        }

        public String formattedTestData() {
            return String.join(", ", testData);
        }
    }

    /** Severity of an informational message shown to the operator. */
    enum PopupType {
        INFO,
        WARNING,
        ERROR
    }

    /**
     * How the operator left the editor of a persisted procedure: {@code procedureId} is the procedure saved or deleted, which is a
     * parent of the edited one when the operator moved up to it, and {@code result} its saved content.
     */
    record ProcedureDialogOutcome(@Nullable UUID procedureId, @Nullable IngestionNode result, boolean cancelled,
                                         boolean deleted) {

        public static ProcedureDialogOutcome saved(UUID procedureId, IngestionNode result) {
            return new ProcedureDialogOutcome(procedureId, result, false, false);
        }

        public static ProcedureDialogOutcome cancelledOutcome() {
            return new ProcedureDialogOutcome(null, null, true, false);
        }

        public static ProcedureDialogOutcome deletedOutcome(UUID procedureId) {
            return new ProcedureDialogOutcome(procedureId, null, false, true);
        }
    }

    record ProcedureExecutionConfirmationResult(Decision decision) {
        public enum Decision {
            PROCEED,
            HALTED
        }

        public static ProcedureExecutionConfirmationResult proceed() {
            return new ProcedureExecutionConfirmationResult(Decision.PROCEED);
        }

        public static ProcedureExecutionConfirmationResult halted() {
            return new ProcedureExecutionConfirmationResult(Decision.HALTED);
        }
    }

    /**
     * Options of the post-failure or post-halt rerun flow. {@code isPrecondition} renames the rerun-step action, {@code
     * atomicRerunAvailable} is false when no atomic procedure has executed, e.g. after a decomposition failure, and {@code halt} tells
     * where the operator halted, which decides whether the run can go on without a rerun.
     */
    record RerunOptions(boolean isPrecondition, boolean atomicRerunAvailable, Halt halt) {

        public enum Halt {
            NONE,
            BEFORE_EXECUTION,
            AFTER_SUCCESS
        }
    }

    /**
     * The operator's next action for an execution item; {@code existingId} and {@code selectedProcedure} are set only for
     * {@link SelectionAction#BROWSE}.
     */
    record UserSelectionResult(SelectionAction action, @Nullable UUID existingId, @Nullable Procedure selectedProcedure) {

        public enum SelectionAction {
            CREATE,
            RETRY,
            BROWSE,
            CANCEL,
            RERUN_TEST_STEP,
            RERUN_ATOMIC_PROCEDURE,
            PROCEED,
            CONTINUE
        }
    }

    /**
     * The execution item a procedure editor is opened for and the services it works with. They are passed per call because they live
     * in the run's request scope, which the singleton {@link OperatorPrompts} cannot inject.
     */
    record ProcedureEditorSession(@NotNull ExecutionItemContext itemContext,
                                         @NotNull SuggestionContext suggestionContext,
                                         @NotNull KnowledgeService knowledgeService,
                                         @NotNull SuggestionService suggestionService,
                                         @NotNull SimilarChildrenService similarChildrenService,
                                         @NotNull UiElementResolutionService elementResolutionService,
                                         @NotNull SatisfiesEdgeService satisfiesEdgeService) {
    }
}
