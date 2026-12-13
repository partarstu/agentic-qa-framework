// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

/**
 * @param confluenceEnabled whether reference documentation is retrieved from Confluence
 * @param sharepointEnabled whether reference documentation is retrieved from SharePoint
 * @param minSimilarityScore the lowest similarity a reference document's hit may have
 */
public record DocumentRetrievalSettings(boolean confluenceEnabled, boolean sharepointEnabled, int maxResults, double minSimilarityScore,
                                        int maxRetrievedPagesPerDocument) {

    public static @NotNull DocumentRetrievalSettings load(@NotNull ConfigSource source) {
        return new DocumentRetrievalSettings(
                source.loadPropertyAsFlag("confluence.retrieval.enabled", "CONFLUENCE_RETRIEVAL_ENABLED").value(),
                source.loadPropertyAsFlag("sharepoint.retrieval.enabled", "SHAREPOINT_RETRIEVAL_ENABLED").value(),
                source.loadPropertyAsInteger("rag.max.results", "RAG_MAX_RESULTS", false).value(),
                source.loadPropertyAsDouble("rag.min.similarity.score", "RAG_MIN_SIMILARITY_SCORE", false).value(),
                source.loadPropertyAsInteger("rag.max.retrieved.pages.per.document", "RAG_MAX_RETRIEVED_PAGES_PER_DOCUMENT",
                        false).value());
    }
}
