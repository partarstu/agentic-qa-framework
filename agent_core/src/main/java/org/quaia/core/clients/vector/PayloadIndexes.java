// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.dto.IndexedTestCase;
import org.quaia.core.dto.JiraIssue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The keyword indexes on the payload fields that the queries of each configured collection filter by. */
final class PayloadIndexes {
    private static final Logger LOG = LoggerFactory.getLogger(PayloadIndexes.class);
    private static final List<String> ISSUE_FIELDS =
            List.of(JiraIssue.PROJECT_KEY_FIELD, JiraIssue.ISSUE_TYPE_FIELD, JiraIssue.STATUS_FIELD);
    private static final List<String> METADATA_FIELDS = List.of("scope", "kind");
    private static final List<String> CONFLUENCE_FIELDS =
            List.of("source", "spaceKey", "pageId", "attachmentId", "documentName", "contentKind");
    private static final List<String> SHAREPOINT_FIELDS =
            List.of("source", "driveId", "folderPath", "folderAncestors", "attachmentId", "documentName", "contentKind");
    private static final List<String> TEST_CASE_FIELDS = List.of(IndexedTestCase.PROJECT_KEY_FIELD, IndexedTestCase.TEST_CASE_KEY_FIELD);

    private final QdrantRestClient qdrant;
    private final Map<String, List<String>> fieldsByCollection = new LinkedHashMap<>();

    // When two kinds share one configured name, the kind listed first gets the collection.
    PayloadIndexes(@NotNull QdrantRestClient qdrant, @NotNull QdrantSettings settings) {
        this.qdrant = qdrant;
        fieldsByCollection.putIfAbsent(settings.ticketsCollectionName(), ISSUE_FIELDS);
        fieldsByCollection.putIfAbsent(settings.metadataCollectionName(), METADATA_FIELDS);
        fieldsByCollection.putIfAbsent(settings.confluenceCollectionName(), CONFLUENCE_FIELDS);
        fieldsByCollection.putIfAbsent(settings.sharepointCollectionName(), SHAREPOINT_FIELDS);
        fieldsByCollection.putIfAbsent(settings.testCasesCollectionName(), TEST_CASE_FIELDS);
    }

    /** The indexed payload fields of the collection, none for a collection that is not configured. */
    @NotNull List<String> fieldsOf(@NotNull String collection) {
        return fieldsByCollection.getOrDefault(collection, List.of());
    }

    /** Creates every index of the collection that does not exist yet. */
    void ensure(@NotNull String collection) {
        for (var field : fieldsOf(collection)) {
            if (qdrant.createKeywordIndex(collection, field)) {
                LOG.info("Created payload index on {} in {}.", field, collection);
            }
        }
    }
}
