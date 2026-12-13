// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto;

import org.junit.jupiter.api.Test;
import org.quaia.knowledge_graph.model.node.Procedure;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link EditorChild} construction and validation logic.
 */
class EditorChildTest {

    // --- DialogStep.New construction ---

    @Test
    void newStep_blankDescription_isBlank() {
        var step = newStep("", true);
        assertThat(step.description()).isBlank();
    }

    @Test
    void newStep_atomicStep_roundtrip() {
        var step = newStep("Click the submit button", true);

        assertThat(step.description()).isEqualTo("Click the submit button");
        assertThat(step.isAtomic()).isTrue();
        assertThat(step.targetUiElementId()).isNull();
        assertThat(step.needsSave()).isFalse();
        assertThat(step.children()).isEmpty();
    }

    @Test
    void newStep_compositeStep_roundtrip() {
        var step = newStep("Fill the login form", false);

        assertThat(step.description()).isEqualTo("Fill the login form");
        assertThat(step.isAtomic()).isFalse();
        assertThat(step.children()).isEmpty();
    }

    @Test
    void newStep_needsSave_true_flagIsPreserved() {
        var step = new EditorChild.New(
                Procedure.createAtomic("TBD", List.of(), "", List.of(), List.of(), false),
                null, null, true, List.of());

        assertThat(step.needsSave()).isTrue();
    }

    @Test
    void linkedStep_delegatesFieldsToWrappedProcedure() {
        var procedure = Procedure.createAtomic("Click OK", List.of(), "Button clicked", List.of(), List.of(), false);
        var step = new EditorChild.Linked(procedure, null);

        assertThat(step.description()).isEqualTo("Click OK");
        assertThat(step.isAtomic()).isTrue();
        assertThat(step.isPrecondition()).isFalse();
        assertThat(step.procedure()).isSameAs(procedure);
    }

    // --- findInvalidComposite ---

    @Test
    void findInvalidComposite_emptyList_returnsEmpty() {
        assertThat(EditorChild.findInvalidComposite(List.of())).isEmpty();
    }

    @Test
    void findInvalidComposite_allAtomic_returnsEmpty() {
        var a = newStep("Click OK", true);
        var b = newStep("Type text", true);

        assertThat(EditorChild.findInvalidComposite(List.of(a, b))).isEmpty();
    }

    @Test
    void findInvalidComposite_compositeWithNoChildren_returnsItsDescription() {
        var bad = newStep("Fill form", false);

        assertThat(EditorChild.findInvalidComposite(List.of(bad))).contains("Fill form");
    }

    @Test
    void findInvalidComposite_compositeWithChildren_returnsEmpty() {
        var leaf = newStep("Click OK", true);
        var good = new EditorChild.New(
                Procedure.createComposite("Fill form", List.of(), "", List.of(), List.of(), false),
                null, null, false, List.of(leaf));

        assertThat(EditorChild.findInvalidComposite(List.of(good))).isEmpty();
    }

    @Test
    void findInvalidComposite_deeplyNestedInvalidComposite_returnsItsDescription() {
        var invalidDeep = newStep("Deep composite", false);
        var mid = new EditorChild.New(
                Procedure.createComposite("Mid composite", List.of(), "", List.of(), List.of(), false),
                null, null, false, List.of(invalidDeep));
        var top = new EditorChild.New(
                Procedure.createComposite("Top composite", List.of(), "", List.of(), List.of(), false),
                null, null, false, List.of(mid));

        assertThat(EditorChild.findInvalidComposite(List.of(top))).contains("Deep composite");
    }

    @Test
    void findInvalidComposite_firstInvalidAmongSiblings_returnsThatOne() {
        var atomic = newStep("Click OK", true);
        var bad = newStep("Empty composite", false);
        var anotherBad = newStep("Another composite", false);

        assertThat(EditorChild.findInvalidComposite(List.of(atomic, bad, newStep("Type text", true), anotherBad)))
                .contains("Empty composite");
    }

    @Test
    void findInvalidComposite_linkedCompositeWithNoInMemoryChildren_returnsEmpty() {
        // Linked steps are persisted in the DB; their children are not held in memory.
        // The validator must not flag them as invalid based on the empty in-memory children list.
        var procedure = Procedure.createComposite("Select date", List.of(), "", List.of(), List.of(), false);
        var linkedComposite = new EditorChild.Linked(procedure, null);

        assertThat(EditorChild.findInvalidComposite(List.of(linkedComposite))).isEmpty();
    }

    private static EditorChild.New newStep(String description, boolean isAtomic) {
        var procedure = isAtomic
                ? Procedure.createAtomic(description, List.of(), "", List.of(), List.of(), false)
                : Procedure.createComposite(description, List.of(), "", List.of(), List.of(), false);
        return new EditorChild.New(procedure, null, null, false, List.of());
    }
}
