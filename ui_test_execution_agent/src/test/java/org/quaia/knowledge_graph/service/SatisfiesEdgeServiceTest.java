// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import dev.langchain4j.data.embedding.Embedding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.edge.SatisfiesEdge;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.repository.PhraseEmbeddingRepository;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository.EmbeddedPhrase;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository.UnsatisfiedPrerequisite;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SatisfiesEdgeServiceTest {

    private SatisfiesEdgeService satisfiesEdgeService;

    @Mock
    private SatisfiesEdgeRepository mockSatisfiesEdgeRepository;
    @Mock
    private PhraseEmbeddingRepository mockPhraseEmbeddingRepository;
    @Mock
    private EmbeddingService mockEmbeddingService;
    @Mock
    private UiTestAgentConfig configMock;

    @BeforeEach
    void setUp() {
        lenient().when(configMock.getSatisfiesSimilarityThreshold()).thenReturn(0.90);
        satisfiesEdgeService = new SatisfiesEdgeService(mockSatisfiesEdgeRepository, mockPhraseEmbeddingRepository, mockEmbeddingService,
                configMock);
    }

    @Test
    void findUnmetPrerequisites_shouldScoreThePrerequisitesAgainstTheEffects_withTheRunThreshold() {
        when(mockEmbeddingService.embedBatch(List.of("the panel edit view is open", "the edit view of the panel is opened")))
                .thenReturn(List.of(Embedding.from(new float[]{1, 0}), Embedding.from(new float[]{0, 1})));
        var unmet = new UnsatisfiedPrerequisite("the panel edit view is open", 0.85, "the edit view of the panel is opened");
        when(mockSatisfiesEdgeRepository.findUnmetPrerequisitePhrases(
                List.of(new EmbeddedPhrase("the panel edit view is open", List.of(1f, 0f))),
                List.of(new EmbeddedPhrase("the edit view of the panel is opened", List.of(0f, 1f))), 0.90)).thenReturn(List.of(unmet));

        var result = satisfiesEdgeService.findUnmetPrerequisites(List.of("the panel edit view is open"),
                List.of("the edit view of the panel is opened"));

        assertThat(result).containsExactly(unmet);
    }

    @Test
    void findUnmetPrerequisites_shouldNeitherEmbedNorQuery_whenThereAreNoPrerequisites() {
        var result = satisfiesEdgeService.findUnmetPrerequisites(List.of(), List.of("the dialog is open"));

        assertThat(result).isEmpty();
        verify(mockEmbeddingService, never()).embedBatch(anyList());
        verify(mockSatisfiesEdgeRepository, never()).findUnmetPrerequisitePhrases(anyList(), anyList(), anyDouble());
    }

    @Test
    void findNegatedEffectNodeIds_shouldResolveTheNegationsAgainstTheCurrentEffects_whenTheProcedureDeclaresSome() {
        var procedure = Procedure.createAtomic("Close dialog", List.of(), "", List.of(), List.of(), false)
                .withNegatedEffects(List.of("the dialog is open"));
        var negatedEffectId = UUID.randomUUID();
        var currentEffects = Set.of(negatedEffectId, UUID.randomUUID());
        when(mockPhraseEmbeddingRepository.findEffectNodesNegatedBy(procedure.id(), currentEffects, 0.90)).thenReturn(Set.of(negatedEffectId));

        var result = satisfiesEdgeService.findNegatedEffectNodeIds(procedure, currentEffects);

        assertThat(result).containsExactly(negatedEffectId);
    }

    @Test
    void findNegatedEffectNodeIds_shouldNotQuery_whenTheProcedureDeclaresNoNegatedEffects() {
        var procedure = Procedure.createAtomic("Open dialog", List.of(), "", List.of(), List.of(), false);

        var result = satisfiesEdgeService.findNegatedEffectNodeIds(procedure, Set.of(UUID.randomUUID()));

        assertThat(result).isEmpty();
        verify(mockPhraseEmbeddingRepository, never()).findEffectNodesNegatedBy(any(), any(), anyDouble());
    }

    @Test
    @DisplayName("persistSatisfiesEdges should persist edges from repo matches")
    void persistSatisfiesEdges_shouldPersistEdgesFromRepoMatches() {
        UUID producerId = UUID.randomUUID();
        UUID consumerId = UUID.randomUUID();
        UUID prereqNodeId = UUID.randomUUID();
        var match = new PhraseEmbeddingRepository.SatisfiesMatch(consumerId, "user logged in", "user logged in", prereqNodeId, 0.95);
        when(mockPhraseEmbeddingRepository.findPrerequisitesSatisfiedByProducer(eq(producerId), anyDouble(), anyInt()))
                .thenReturn(List.of(match));

        satisfiesEdgeService.persistSatisfiesEdges(producerId);

        ArgumentCaptor<List<SatisfiesEdge>> captor = ArgumentCaptor.forClass(List.class);
        verify(mockSatisfiesEdgeRepository).persistSatisfiesEdges(captor.capture());

        List<SatisfiesEdge> edges = captor.getValue();
        assertThat(edges).hasSize(1);
        assertThat(edges.get(0).producerId()).isEqualTo(producerId);
        assertThat(edges.get(0).consumerId()).isEqualTo(consumerId);
        assertThat(edges.get(0).score()).isEqualTo(0.95);
    }

    @Test
    @DisplayName("persistSatisfiesEdges should not call repo when no matches found")
    void persistSatisfiesEdges_shouldNotPersistWhenNoMatches() {
        UUID producerId = UUID.randomUUID();

        when(mockPhraseEmbeddingRepository.findPrerequisitesSatisfiedByProducer(eq(producerId), anyDouble(), anyInt()))
                .thenReturn(List.of());

        satisfiesEdgeService.persistSatisfiesEdges(producerId);

        verify(mockSatisfiesEdgeRepository, never()).persistSatisfiesEdges(anyList());
    }

    @Test
    @DisplayName("persistSatisfiesEdges should deduplicate by max score per consumer")
    void persistSatisfiesEdges_shouldDeduplicateByMaxScore() {
        UUID producerId = UUID.randomUUID();
        UUID consumerId = UUID.randomUUID();
        UUID prereqNodeId = UUID.randomUUID();

        var match1 = new PhraseEmbeddingRepository.SatisfiesMatch(consumerId, "effect 1", "prereq 1", prereqNodeId, 0.90);
        var match2 = new PhraseEmbeddingRepository.SatisfiesMatch(consumerId, "effect 2", "prereq 1", prereqNodeId, 0.95);
        when(mockPhraseEmbeddingRepository.findPrerequisitesSatisfiedByProducer(eq(producerId), anyDouble(), anyInt()))
                .thenReturn(List.of(match1, match2));

        satisfiesEdgeService.persistSatisfiesEdges(producerId);

        ArgumentCaptor<List<SatisfiesEdge>> captor = ArgumentCaptor.forClass(List.class);
        verify(mockSatisfiesEdgeRepository).persistSatisfiesEdges(captor.capture());

        List<SatisfiesEdge> edges = captor.getValue();
        assertThat(edges).hasSize(1);
        assertThat(edges.get(0).score()).isEqualTo(0.95);
    }

    @Test
    @DisplayName("persistSatisfiesEdges should link the effects of earlier procedures to the executed procedure's prerequisites")
    void persistSatisfiesEdges_shouldPersistEdgesWhereTheExecutedProcedureIsTheConsumer() {
        UUID taughtId = UUID.randomUUID();
        UUID enablingId = UUID.randomUUID();
        UUID otherEnablingId = UUID.randomUUID();
        UUID prereqNodeId = UUID.randomUUID();
        when(mockPhraseEmbeddingRepository.findEffectsSatisfyingConsumer(eq(taughtId), anyDouble(), anyInt())).thenReturn(List.of(
                new PhraseEmbeddingRepository.ProducerMatch(enablingId, "Panel edit view is opened", "Panel edit view is opened",
                        prereqNodeId, 0.99),
                new PhraseEmbeddingRepository.ProducerMatch(otherEnablingId, "Edit view of the panel is shown", "Panel edit view is opened",
                        prereqNodeId, 0.91)));

        satisfiesEdgeService.persistSatisfiesEdges(taughtId);

        ArgumentCaptor<List<SatisfiesEdge>> captor = ArgumentCaptor.forClass(List.class);
        verify(mockSatisfiesEdgeRepository).persistSatisfiesEdges(captor.capture());
        assertThat(captor.getValue())
                .extracting(SatisfiesEdge::producerId, SatisfiesEdge::consumerId, SatisfiesEdge::prerequisiteNodeId, SatisfiesEdge::score)
                .containsExactlyInAnyOrder(
                        tuple(enablingId, taughtId, prereqNodeId, 0.99),
                        tuple(otherEnablingId, taughtId, prereqNodeId, 0.91));
    }

    @Test
    @DisplayName("findUnsatisfiedPrerequisites should delegate to repository")
    void findUnsatisfiedPrerequisites_shouldDelegateToRepository() {
        UUID stepId = UUID.randomUUID();
        java.util.Set<UUID> effectIds = java.util.Set.of(UUID.randomUUID(), UUID.randomUUID());
        var repoResult = List.of(new UnsatisfiedPrerequisite("missing prereq 1", 0.0, null));

        when(mockSatisfiesEdgeRepository.findUnsatisfiedPrerequisites(eq(stepId), eq(effectIds), anyDouble()))
                .thenReturn(repoResult);

        List<UnsatisfiedPrerequisite> actualMissing = satisfiesEdgeService.findUnsatisfiedPrerequisites(stepId, effectIds);

        assertThat(actualMissing).isEqualTo(repoResult);
        verify(mockSatisfiesEdgeRepository).findUnsatisfiedPrerequisites(eq(stepId), eq(effectIds), anyDouble());
    }
}
