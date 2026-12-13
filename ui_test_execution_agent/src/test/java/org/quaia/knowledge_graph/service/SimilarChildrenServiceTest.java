// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.dto.EditorChild;
import org.quaia.knowledge_graph.model.node.Procedure;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SimilarChildrenServiceTest {
    @Mock
    private KnowledgeService knowledgeService;

    @Test
    void findStepsWithSimilarProcedures_shouldReturnTheIndicesOfStepsWithASimilarProcedure() {
        var similar = procedure("click the Save button");
        var steps = List.<EditorChild>of(newStep("press Save"), newStep("type the name"));
        when(knowledgeService.findTopMatches("press Save")).thenReturn(List.of(similar));
        when(knowledgeService.findTopMatches("type the name")).thenReturn(List.of());

        var indices = new SimilarChildrenService(knowledgeService).findStepsWithSimilarProcedures(steps, Set.of());

        assertThat(indices).containsExactly(0);
    }

    @Test
    void findStepsWithSimilarProcedures_shouldIgnoreAProcedureAlreadyLinkedAsAnotherStep() {
        var linked = procedure("click the Save button");
        when(knowledgeService.findTopMatches("press Save")).thenReturn(List.of(linked));

        var indices = new SimilarChildrenService(knowledgeService)
                .findStepsWithSimilarProcedures(List.of(newStep("press Save")), Set.of(linked.id()));

        assertThat(indices).isEmpty();
    }

    @Test
    void findStepsWithSimilarProcedures_shouldSkipAStep_whenItsSimilarityCheckFails() {
        when(knowledgeService.findTopMatches("press Save")).thenThrow(new IllegalStateException("the graph is unreachable"));
        when(knowledgeService.findTopMatches("type the name")).thenReturn(List.of(procedure("enter the name")));

        var indices = new SimilarChildrenService(knowledgeService)
                .findStepsWithSimilarProcedures(List.of(newStep("press Save"), newStep("type the name")), Set.of());

        assertThat(indices).containsExactly(1);
    }

    private static EditorChild newStep(String description) {
        return new EditorChild.New(procedure(description), null, null, true, List.of());
    }

    private static Procedure procedure(String description) {
        return Procedure.createAtomic(description, List.of(), "", List.of(), List.of(), false);
    }
}
