// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import dev.langchain4j.data.embedding.Embedding;
import io.avaje.inject.PostConstruct;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.repository.EmbeddingModelIdentity;
import org.quaia.knowledge_graph.repository.GraphReembeddingRepository;
import org.quaia.knowledge_graph.repository.GraphReembeddingRepository.EmbeddedNodeKind;
import org.quaia.knowledge_graph.repository.GraphReembeddingRepository.NodeText;
import org.quaia.knowledge_graph.repository.PhraseEmbeddingRepository;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository;

import static org.quaia.knowledge_graph.service.EmbeddingService.MODEL_NAME;

/**
 * Re-embeds the knowledge graph at startup when its vectors come from another model than this agent's: procedures, phrases and UI
 * elements, then the {@code SATISFIES} edges, whose scores come from the vectors. The model is recorded last, so an interrupted pass is
 * repeated whole on the next start.
 */
@Singleton
class GraphReembeddingService {
    private static final Logger LOG = LoggerFactory.getLogger(GraphReembeddingService.class);

    private final EmbeddingModelIdentity identity;
    private final GraphReembeddingRepository repository;
    private final EmbeddingService embeddingService;
    private final SatisfiesEdgeService satisfiesEdgeService;

    // SatisfiesEdgeService is request-scoped, but holds no request state, so this startup task builds its own from the shared beans.
    @Inject
    GraphReembeddingService(@NotNull EmbeddingModelIdentity identity, @NotNull GraphReembeddingRepository repository,
                            @NotNull EmbeddingService embeddingService, @NotNull SatisfiesEdgeRepository satisfiesEdgeRepository,
                            @NotNull PhraseEmbeddingRepository phraseEmbeddingRepository, @NotNull UiTestAgentConfig config) {
        this(identity, repository, embeddingService,
                new SatisfiesEdgeService(satisfiesEdgeRepository, phraseEmbeddingRepository, embeddingService, config));
    }

    GraphReembeddingService(@NotNull EmbeddingModelIdentity identity, @NotNull GraphReembeddingRepository repository,
                            @NotNull EmbeddingService embeddingService, @NotNull SatisfiesEdgeService satisfiesEdgeService) {
        this.identity = identity;
        this.repository = repository;
        this.embeddingService = embeddingService;
        this.satisfiesEdgeService = satisfiesEdgeService;
    }

    @PostConstruct
    void reembedOnStartup() {
        StartupDatabaseTasks.runUnlessDatabaseUnreachable("graph re-embedding", this::reembedIfModelChanged);
    }

    void reembedIfModelChanged() {
        var recordedModel = identity.recorded();
        if (recordedModel.filter(MODEL_NAME::equals).isPresent()) {
            LOG.debug("The knowledge graph is embedded with {}", MODEL_NAME);
            return;
        }
        LOG.info("Re-embedding the knowledge graph from {} to {}", recordedModel.orElse("an unrecorded model"), MODEL_NAME);
        for (var kind : EmbeddedNodeKind.values()) {
            reembed(kind);
        }
        recomputeSatisfiesEdges();
        identity.record(MODEL_NAME);
        LOG.info("Re-embedded the knowledge graph with {}", MODEL_NAME);
    }

    private void reembed(EmbeddedNodeKind kind) {
        var nodes = repository.findTexts(kind);
        if (nodes.isEmpty()) {
            LOG.info("Re-embedding: no {} nodes", kind);
            return;
        }
        var embeddings = embeddingService.embedBatch(nodes.stream().map(NodeText::text).toList());
        repository.updateEmbeddings(kind, nodes, embeddings.stream().map(Embedding::vector).toList());
        LOG.info("Re-embedding: {} {} nodes re-embedded", nodes.size(), kind);
    }

    // Like after an execution, an edge that cannot be computed is logged and created by the next execution of its producer.
    private void recomputeSatisfiesEdges() {
        repository.deleteAllSatisfiesEdges();
        var producers = repository.findProceduresWithEffects();
        producers.forEach(satisfiesEdgeService::persistSatisfiesEdges);
        LOG.info("Re-embedding: SATISFIES edges recomputed for {} procedure(s) with effects", producers.size());
    }
}
