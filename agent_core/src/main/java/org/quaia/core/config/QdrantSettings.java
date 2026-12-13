// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.Optional;

/**
 * @param confluenceCollectionName the collection of the Confluence pages and attachments that reviews retrieve reference documentation
 *                                 from
 * @param sharepointCollectionName the collection of the SharePoint files that reviews retrieve reference documentation from
 * @param testCasesCollectionName  the collection of the saved test cases, which the test case design searches for duplicates
 * @param upsertBatchSize          the most points one upsert request to the vector database carries
 */
public record QdrantSettings(@NotNull String url, @NotNull Optional<String> apiKey, @NotNull Duration timeout,
                             @NotNull String ticketsCollectionName, @NotNull String metadataCollectionName,
                             @NotNull String confluenceCollectionName, @NotNull String sharepointCollectionName,
                             @NotNull String testCasesCollectionName, int upsertBatchSize) {

    @Override
    public @NotNull String toString() {
        return "QdrantSettings[url=%s, timeout=%s]".formatted(url, timeout);
    }

    public static @NotNull QdrantSettings load(@NotNull ConfigSource source) {
        return new QdrantSettings(
                source.loadPropertyAsString("qdrant.url", "QDRANT_URL", false).value(),
                ConfigSource.nonBlank(source.loadPropertyAsString("qdrant.api.key", "QDRANT_API_KEY", true)),
                Duration.ofSeconds(source.loadPropertyAsInteger("qdrant.timeout.seconds", "QDRANT_TIMEOUT_SECONDS", false).value()),
                source.loadPropertyAsString("qdrant.tickets.collection.name", "QDRANT_TICKETS_COLLECTION_NAME", false).value(),
                source.loadPropertyAsString("qdrant.metadata.collection.name", "QDRANT_METADATA_COLLECTION_NAME", false).value(),
                source.loadPropertyAsString("qdrant.confluence.collection.name", "QDRANT_CONFLUENCE_COLLECTION_NAME", false).value(),
                source.loadPropertyAsString("qdrant.sharepoint.collection.name", "QDRANT_SHAREPOINT_COLLECTION_NAME", false).value(),
                source.loadPropertyAsString("qdrant.test.cases.collection.name", "QDRANT_TEST_CASES_COLLECTION_NAME", false).value(),
                source.loadPropertyAsInteger("qdrant.upsert.batch.size", "QDRANT_UPSERT_BATCH_SIZE", false).value());
    }
}
