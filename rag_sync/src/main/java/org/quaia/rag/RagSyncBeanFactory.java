// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import io.avaje.inject.Lazy;
import org.quaia.core.clients.confluence.ConfluenceClient;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.graph.GraphClient;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.vector.EmbeddingServiceModel;
import org.quaia.core.utils.ImageNormalizer;
import org.quaia.core.utils.PdfPageRenderer;

import static io.avaje.inject.Lazy.Kind.PROVIDER;

/** The clients of the external services and the shared document helpers that the RAG sync builds once per process. */
@Factory
class RagSyncBeanFactory {

    @Bean
    DocumentConversionClient documentConversionClient(RagSyncConfig config) {
        return new DocumentConversionClient(config);
    }

    @Bean
    JiraRestClient jiraRestClient(RagSyncConfig config, DocumentConversionClient documentConversion) {
        return new JiraRestClient(config.jira(), documentConversion);
    }

    @Bean
    ImageNormalizer imageNormalizer(RagSyncConfig config) {
        return new ImageNormalizer(config.getMaxImageDimension());
    }

    @Bean
    PdfPageRenderer pdfPageRenderer(RagSyncConfig config, ImageNormalizer imageNormalizer) {
        return new PdfPageRenderer(config.getRenderDpi(), imageNormalizer);
    }

    @Bean
    EmbeddingServiceModel embeddingServiceModel(RagSyncConfig config) {
        return new EmbeddingServiceModel(config);
    }

    @Bean
    @Lazy(PROVIDER)
    ConfluenceClient confluenceClient(RagSyncConfig config) {
        return new ConfluenceClient(config.confluence());
    }

    @Bean
    @Lazy(PROVIDER)
    GraphClient graphClient(RagSyncConfig config) {
        return new GraphClient(config.sharePoint());
    }
}
