// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import io.avaje.inject.Lazy;
import io.avaje.inject.Prototype;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;

import static io.avaje.inject.Lazy.Kind.PROVIDER;

/** Provides the vector search, the document retrieval and the writes of the vector and metadata collections through a {@code Provider}. */
@Factory
public class VectorSearchFactory {

    // Lazy, so that an agent which never searches the vector database does not create its clients.
    @Bean
    @Lazy(PROVIDER)
    VectorSearch vectorSearch(AgentConfig config) {
        return new VectorSearch(new EmbeddingServiceModel(config), new QdrantRestClient(config.qdrant()),
                config.qdrant().metadataCollectionName());
    }

    @Bean
    @Lazy(PROVIDER)
    DocumentRetrieval documentRetrieval(VectorSearch vectorSearch, AgentConfig config, BudgetManager budgetManager) {
        return new DocumentRetrieval(vectorSearch, config, budgetManager);
    }

    // A new instance per injection, because the collections an instance has ensured are only valid for the run that ensured them.
    @Bean
    @Prototype
    VectorIndex vectorIndex(AgentConfig config) {
        var qdrant = new QdrantRestClient(config.qdrant());
        return new VectorIndex(new EmbeddingServiceModel(config), qdrant, config.qdrant().metadataCollectionName(),
                new PayloadIndexes(qdrant, config.qdrant()), config.qdrant().upsertBatchSize());
    }

    @Bean
    @Prototype
    MetadataRecords metadataRecords(AgentConfig config) {
        return MetadataRecords.ofMetadataCollection(config);
    }
}
