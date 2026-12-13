// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.repository.ProcedureRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class DecompositionServiceTest {

    private DecompositionService decompositionService;

    @Mock
    private ProcedureRepository mockRepository;

    @Mock
    private UiTestAgentConfig configMock;

    @BeforeEach
    void setUp() {
        
        lenient().when(configMock.getKnowledgeMaxDepth()).thenReturn(5);
        decompositionService = new DecompositionService(mockRepository, configMock);
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    @DisplayName("decompose should return singleton list for atomic procedure")
    void decompose_shouldReturnSingletonList_whenAtomic() {
        UUID id = UUID.randomUUID();
        Procedure procedure = Procedure.createAtomic("atomic", List.of(), "results", List.of(), List.of(), false);
        // Procedure records generate random UUID if not specified, but Procedure.createAtomic doesn't allow specifying it.
        // Wait, I should check how to create a Procedure with a specific ID if I need to mock it.
        
        when(mockRepository.findById(any())).thenReturn(Optional.of(procedure));

        List<Procedure> result = decompositionService.decompose(id);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).description()).isEqualTo("atomic");
    }

    @Test
    @DisplayName("decompose should recursively find children for composite procedure")
    void decompose_shouldRecursivelyFindChildren_whenComposite() {
        UUID rootId = UUID.randomUUID();
        Procedure root = Procedure.createComposite("root", List.of(), "results", List.of(), List.of(), false);
        Procedure child1 = Procedure.createAtomic("child1", List.of(), "results", List.of(), List.of(), false);
        Procedure child2 = Procedure.createAtomic("child2", List.of(), "results", List.of(), List.of(), false);

        when(mockRepository.findById(any())).thenReturn(Optional.of(root));
        when(mockRepository.findChildrenOrdered(any())).thenReturn(List.of(child1, child2));

        List<Procedure> result = decompositionService.decompose(rootId);

        assertThat(result).hasSize(2);
        assertThat(result).containsExactly(child1, child2);
    }

    @Test
    @DisplayName("getChildrenOrdered should reuse the traversal performed by decompose")
    void getChildrenOrdered_shouldReuseDecompositionTraversal() {
        UUID rootId = UUID.randomUUID();
        Procedure root = Procedure.createComposite("root", List.of(), "results", List.of(), List.of(), false);
        Procedure child1 = Procedure.createAtomic("child1", List.of(), "results", List.of(), List.of(), false);
        Procedure child2 = Procedure.createAtomic("child2", List.of(), "results", List.of(), List.of(), false);

        when(mockRepository.findById(any())).thenReturn(Optional.of(root));
        when(mockRepository.findChildrenOrdered(root.id())).thenReturn(List.of(child1, child2));

        decompositionService.decompose(rootId);
        List<Procedure> children = decompositionService.getChildrenOrdered(root.id());

        assertThat(children).containsExactly(child1, child2);
        verify(mockRepository, times(1)).findChildrenOrdered(root.id());
    }

    @Test
    @DisplayName("getChildrenOrdered should query the repository for a parent not yet traversed")
    void getChildrenOrdered_shouldQueryRepository_whenNotCached() {
        Procedure child = Procedure.createAtomic("child", List.of(), "results", List.of(), List.of(), false);
        UUID parentId = UUID.randomUUID();

        when(mockRepository.findChildrenOrdered(parentId)).thenReturn(List.of(child));

        assertThat(decompositionService.getChildrenOrdered(parentId)).containsExactly(child);
        verify(mockRepository, times(1)).findChildrenOrdered(parentId);
    }

    @Test
    @DisplayName("invalidateCache should clear cached children")
    void invalidateCache_shouldClearCachedChildren() {
        Procedure child = Procedure.createAtomic("child", List.of(), "results", List.of(), List.of(), false);
        UUID parentId = UUID.randomUUID();

        when(mockRepository.findChildrenOrdered(parentId)).thenReturn(List.of(child));

        decompositionService.getChildrenOrdered(parentId);
        decompositionService.invalidateCache();
        decompositionService.getChildrenOrdered(parentId);

        verify(mockRepository, times(2)).findChildrenOrdered(parentId);
    }
}
