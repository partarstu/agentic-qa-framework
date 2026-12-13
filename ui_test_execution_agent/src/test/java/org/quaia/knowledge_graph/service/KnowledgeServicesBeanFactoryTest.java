// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.knowledge_graph.service.KnowledgeServicesBeanFactory.ElementLocationHistoryLookup;
import org.quaia.knowledge_graph.service.KnowledgeServicesBeanFactory.LocationHistoryRecorder;
import org.quaia.knowledge_graph.repository.ProcedureRepository;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KnowledgeServicesBeanFactoryTest {

    @Mock
    private ProcedureRepository mockRepository;

    @Mock
    private AsyncExecutionPersistenceService mockAsyncService;

    private KnowledgeServicesBeanFactory factory;

    @BeforeEach
    void setUp() {
        factory = new KnowledgeServicesBeanFactory(mockRepository);
    }

    @Test
    @DisplayName("locationHistoryRecorder always delegates, since failed locations are recorded as anomalies regardless of collection")
    void locationHistoryRecorder_shouldDelegate() {
        LocationHistoryRecorder recorder = factory.locationHistoryRecorder(mockAsyncService);
        UUID elementId = UUID.randomUUID();
        recorder.record(elementId, true, 100);

        verify(mockAsyncService).updateElementStability(elementId, true, 100);
    }

    @Test
    @DisplayName("elementStabilityLookup should delegate to repository even when collection is disabled")
    void elementStabilityLookup_shouldDelegateToRepositoryEvenWhenCollectionDisabled() {
        UUID elementId = UUID.randomUUID();
        when(mockRepository.getElementLocationHistory(elementId)).thenReturn(Optional.empty());

        ElementLocationHistoryLookup lookup = factory.elementStabilityLookup();
        lookup.lookup(elementId);

        verify(mockRepository).getElementLocationHistory(elementId);
    }
}
