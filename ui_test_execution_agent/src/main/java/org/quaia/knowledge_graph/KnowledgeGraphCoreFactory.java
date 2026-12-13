// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import dev.langchain4j.model.embedding.EmbeddingModel;
import io.avaje.inject.Bean;
import io.avaje.inject.Component;
import io.avaje.inject.Factory;
import org.quaia.knowledge_graph.repository.EmbeddingModelIdentity;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport;
import org.quaia.knowledge_graph.repository.PhraseEmbeddingRepository;
import org.quaia.knowledge_graph.repository.ProcedureRepository;
import org.quaia.knowledge_graph.service.EmbeddingService;

/**
 * Wires the shared knowledge graph components of the knowledge-graph-core module into this agent.
 */
@Factory
@Component.Import({Neo4jRepositorySupport.class, ProcedureRepository.class, PhraseEmbeddingRepository.class, EmbeddingService.class,
        EmbeddingModelIdentity.class})
class KnowledgeGraphCoreFactory {

    @Bean
    EmbeddingModel embeddingModel(EmbeddingService embeddingService) {
        return embeddingService.getModel();
    }
}
