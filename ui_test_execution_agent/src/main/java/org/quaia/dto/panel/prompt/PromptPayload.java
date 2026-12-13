// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto.panel.prompt;

import org.jetbrains.annotations.Nullable;
import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;
import org.quaia.panel.OperatorPrompts.PopupType;
import org.quaia.panel.OperatorPrompts.UserSelectionResult.SelectionAction;

import java.util.List;
import java.util.UUID;

/**
 * What a prompt shows the operator, one record per prompt type, each with the answer record the browser sends back. The type
 * travels next to the payload, so neither is serialized with a type field.
 */
public sealed interface PromptPayload {

    /** The answer of the prompts that only inform the operator. */
    record Acknowledgement() {
    }

    record ItemView(String description, List<String> testData, boolean precondition) {
        public ItemView {
            testData = List.copyOf(testData);
        }
    }

    record StartStep(List<StepRow> steps) implements PromptPayload {
        public StartStep {
            steps = List.copyOf(steps);
        }

        public record StepRow(String description, List<String> testData, @Nullable String expectedResults) {
            public StepRow {
                testData = List.copyOf(testData);
            }
        }

        /** {@code stepIndex} is the 0-based step to start from, or {@link #ABORT}. */
        public record Answer(int stepIndex) {
            public static final int ABORT = -1;
        }
    }

    record Confirmation(String procedureDescription, List<String> ancestors, ItemView item, boolean beforeExecution)
            implements PromptPayload {
        public Confirmation {
            ancestors = List.copyOf(ancestors);
        }
    }

    record NextAction(String message, String itemDescription, boolean precondition, List<SelectionAction> actions)
            implements PromptPayload {
        public NextAction {
            actions = List.copyOf(actions);
        }

        /** {@code procedureId} is the browsed procedure, set only for {@link SelectionAction#BROWSE}. */
        public record Answer(SelectionAction action, @Nullable UUID procedureId) {
        }
    }

    record Message(String title, String message, PopupType severity, @Nullable String screenshotId) implements PromptPayload {
    }

    record VerificationFailure(String verification, String reason, @Nullable String screenshotId) implements PromptPayload {
    }

    record FailureContextCapture(ErrorCategory category, String symptom, List<ErrorCategory> categories) implements PromptPayload {
        public FailureContextCapture {
            categories = List.copyOf(categories);
        }

        public record Answer(Choice choice, @Nullable ErrorCategory category, @Nullable String symptom, @Nullable String resolution) {
        }

        public enum Choice {
            SUBMIT,
            DISMISS
        }
    }

    /** {@code create} is true for a new procedure, whose editor offers AI suggestions and no deletion. */
    record ProcedureEditor(boolean create, ItemView item, EditorNode node) implements PromptPayload {

        /** {@code node} is the saved procedure for {@code SAVE}; {@code procedureId} the deleted one for {@code DELETE}. */
        public record Answer(Outcome outcome, @Nullable SavedNode node, @Nullable UUID procedureId) {
        }

        public enum Outcome {
            SAVE,
            CANCEL,
            DELETE
        }
    }

    /** The fields of a procedure the operator edits in the procedure editor. */
    record EditorFields(String description, @Nullable String additionalInfo, boolean atomic, boolean optional,
                               List<String> prerequisites, List<String> effects, List<String> negatedEffects, List<String> testData,
                               String expectedResults) {
        public EditorFields {
            prerequisites = List.copyOf(prerequisites);
            effects = List.copyOf(effects);
            negatedEffects = List.copyOf(negatedEffects);
            testData = List.copyOf(testData);
        }
    }

    /**
     * A procedure loaded into the procedure editor: {@code id} is null for one not persisted yet, and {@code parents} and {@code
     * testCases} name what uses it, for the warning before its deletion.
     */
    record EditorNode(@Nullable UUID id, boolean precondition, EditorFields fields, @Nullable ElementCard targetElement,
                             List<ChildRow> children, List<String> parents, List<String> testCases) {
        public EditorNode {
            children = List.copyOf(children);
            parents = List.copyOf(parents);
            testCases = List.copyOf(testCases);
        }

        /** A child step; {@code id} is null while it is only a suggested description that the operator still has to edit and save. */
        public record ChildRow(@Nullable UUID id, String description, boolean atomic, boolean precondition, List<String> effects,
                               List<String> negatedEffects, @Nullable String screenshotId) {
            public ChildRow {
                effects = List.copyOf(effects);
                negatedEffects = List.copyOf(negatedEffects);
            }
        }
    }

    /** A UI element as the procedure editor shows it; {@code screenshotId} names the prompt image of its screenshot, if it has one. */
    record ElementCard(UUID id, String name, String description, String locationDetails, String pageSummary, boolean dataDependent,
                              @Nullable String screenshotId) {
    }

    /**
     * A procedure the procedure editor saves: {@code id} names the persisted procedure it replaces, if any, and every child is a
     * persisted procedure, since the editor saves a child before its parent.
     */
    record SavedNode(@Nullable UUID id, boolean precondition, EditorFields fields, @Nullable UUID targetElementId,
                            List<UUID> childIds) {
        public SavedNode {
            childIds = List.copyOf(childIds);
        }
    }
}
