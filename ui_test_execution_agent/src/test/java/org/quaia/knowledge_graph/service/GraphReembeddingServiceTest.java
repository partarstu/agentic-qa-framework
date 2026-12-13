// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import dev.langchain4j.data.embedding.Embedding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.knowledge_graph.repository.EmbeddingModelIdentity;
import org.quaia.knowledge_graph.repository.GraphReembeddingRepository;
import org.quaia.knowledge_graph.repository.GraphReembeddingRepository.NodeText;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.knowledge_graph.repository.GraphReembeddingRepository.EmbeddedNodeKind.PHRASE;
import static org.quaia.knowledge_graph.repository.GraphReembeddingRepository.EmbeddedNodeKind.PROCEDURE;
import static org.quaia.knowledge_graph.repository.GraphReembeddingRepository.EmbeddedNodeKind.UI_ELEMENT;
import static org.quaia.knowledge_graph.service.EmbeddingService.MODEL_NAME;

@ExtendWith(MockitoExtension.class)
class GraphReembeddingServiceTest {
    private static final List<NodeText> PROCEDURES = List.of(new NodeText("p1", "Log in"), new NodeText("p2", "Log out"));
    private static final List<NodeText> PHRASES = List.of(new NodeText("ph1", "the user is logged in"));
    private static final List<NodeText> ELEMENTS = List.of(new NodeText("e1", "Login button"));

    @Mock
    private EmbeddingModelIdentity identity;
    @Mock
    private GraphReembeddingRepository repository;
    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private SatisfiesEdgeService satisfiesEdgeService;

    private GraphReembeddingService service;

    @BeforeEach
    void setUp() {
        service = new GraphReembeddingService(identity, repository, embeddingService, satisfiesEdgeService);
    }

    @Test
    void reembedIfModelChanged_shouldChangeNothing_whenTheGraphIsEmbeddedWithTheModel() {
        when(identity.recorded()).thenReturn(Optional.of(MODEL_NAME));

        service.reembedIfModelChanged();

        verifyNoInteractions(repository, embeddingService, satisfiesEdgeService);
        verify(identity, never()).record(anyString());
    }

    @Test
    void reembedIfModelChanged_shouldReembedEveryKindAndRecomputeTheEdges_beforeRecordingTheModel() {
        var producer = UUID.randomUUID();
        when(identity.recorded()).thenReturn(Optional.of("bge-small-en-v15"));
        stubTexts();
        when(repository.findProceduresWithEffects()).thenReturn(List.of(producer));

        service.reembedIfModelChanged();

        var order = inOrder(repository, satisfiesEdgeService, identity);
        order.verify(repository).updateEmbeddings(eq(PROCEDURE), eq(PROCEDURES), vectorsOf(6f, 7f));
        order.verify(repository).updateEmbeddings(eq(PHRASE), eq(PHRASES), vectorsOf(21f));
        order.verify(repository).updateEmbeddings(eq(UI_ELEMENT), eq(ELEMENTS), vectorsOf(12f));
        order.verify(repository).deleteAllSatisfiesEdges();
        order.verify(satisfiesEdgeService).persistSatisfiesEdges(producer);
        order.verify(identity).record(MODEL_NAME);
    }

    @Test
    void reembedIfModelChanged_shouldReembed_whenNoModelIsRecordedAndSkipAnEmptyKind() {
        when(identity.recorded()).thenReturn(Optional.empty());
        when(repository.findTexts(PROCEDURE)).thenReturn(List.of());
        when(repository.findTexts(PHRASE)).thenReturn(List.of());
        when(repository.findTexts(UI_ELEMENT)).thenReturn(ELEMENTS);
        stubEmbeddings(List.of("Login button"));
        when(repository.findProceduresWithEffects()).thenReturn(List.of());

        service.reembedIfModelChanged();

        verify(repository, never()).updateEmbeddings(eq(PROCEDURE), any(), any());
        verify(repository).updateEmbeddings(eq(UI_ELEMENT), eq(ELEMENTS), any());
        verify(repository).deleteAllSatisfiesEdges();
        verify(identity).record(MODEL_NAME);
    }

    @Test
    void reembedIfModelChanged_shouldKeepTheRecordedModel_whenAWriteFails() {
        when(identity.recorded()).thenReturn(Optional.of("bge-small-en-v15"));
        when(repository.findTexts(PROCEDURE)).thenReturn(PROCEDURES);
        stubEmbeddings(List.of("Log in", "Log out"));
        doThrow(new IllegalStateException("write failed")).when(repository).updateEmbeddings(eq(PROCEDURE), any(), any());

        assertThatThrownBy(() -> service.reembedIfModelChanged()).isInstanceOf(IllegalStateException.class).hasMessage("write failed");

        verify(identity, never()).record(anyString());
        verify(repository, never()).deleteAllSatisfiesEdges();
    }

    @Test
    void reembedOnStartup_shouldSkipThePass_whenNeo4jIsUnreachable() {
        when(identity.recorded()).thenThrow(new DatabaseConnectionException("Neo4j connection failed", new RuntimeException("down")));

        assertThatCode(() -> service.reembedOnStartup()).doesNotThrowAnyException();

        verifyNoInteractions(repository, embeddingService);
        verify(identity, never()).record(anyString());
    }

    private void stubTexts() {
        when(repository.findTexts(PROCEDURE)).thenReturn(PROCEDURES);
        when(repository.findTexts(PHRASE)).thenReturn(PHRASES);
        when(repository.findTexts(UI_ELEMENT)).thenReturn(ELEMENTS);
        stubEmbeddings(List.of("Log in", "Log out"));
        stubEmbeddings(List.of("the user is logged in"));
        stubEmbeddings(List.of("Login button"));
    }

    // Each text's vector holds its length, so the test can tell which vector reached which node.
    private void stubEmbeddings(List<String> texts) {
        when(embeddingService.embedBatch(texts)).thenReturn(texts.stream().map(text -> new Embedding(new float[]{text.length()})).toList());
    }

    private static List<float[]> vectorsOf(Float... firstValues) {
        return argThat(vectors -> vectors.stream().map(vector -> vector[0]).toList().equals(List.of(firstValues)));
    }
}
