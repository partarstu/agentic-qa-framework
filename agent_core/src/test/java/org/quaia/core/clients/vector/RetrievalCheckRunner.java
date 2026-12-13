// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.DocumentRetrieval.RetrievalScope;
import org.quaia.core.clients.vector.VectorFilter.HasId;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;
import org.quaia.core.manager.BudgetManager;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static java.util.Collections.unmodifiableMap;

/**
 * Runs the queries of the retrieval check through {@link DocumentRetrieval} and returns per query the ranked source documents with
 * their pages, scores and texts, in the form of the stored reference result.
 */
final class RetrievalCheckRunner {
    private static final Logger LOG = LoggerFactory.getLogger(RetrievalCheckRunner.class);
    // A score query needs no payload, but an empty field list would return the whole one, page images included.
    private static final List<String> SCORE_PAYLOAD_FIELDS = List.of("partIndex");

    private final VectorSearch vectorSearch;
    private final AgentConfig config;
    private final DocumentRetrieval retrieval;

    RetrievalCheckRunner(@NotNull VectorSearch vectorSearch, @NotNull AgentConfig config, @NotNull BudgetManager budgetManager) {
        this.vectorSearch = vectorSearch;
        this.config = config;
        this.retrieval = new DocumentRetrieval(vectorSearch, config, budgetManager);
    }

    /** The runner on the Qdrant, the embedding service and the collections of the configuration, as the agents build their search. */
    static @NotNull RetrievalCheckRunner of(@NotNull AgentConfig config) {
        return new RetrievalCheckRunner(new VectorSearchFactory().vectorSearch(config), config, new BudgetManager(config));
    }

    /** Runs the queries in their order and returns the ranked documents of each by query id. */
    @NotNull Map<String, List<RankedDocument>> run(@NotNull List<Query> queries) {
        var results = new LinkedHashMap<String, List<RankedDocument>>();
        for (var query : queries) {
            LOG.info("Running query {} of the retrieval check...", query.id());
            results.put(query.id(), rankedDocuments(query.text(), query.scope().toRetrievalScope()));
        }
        return unmodifiableMap(results);
    }

    // The pages arrive grouped by document, best document first, so a document is ranked by its first page.
    private List<RankedDocument> rankedDocuments(String text, RetrievalScope scope) {
        var pages = retrieval.retrieve(List.of(text), scope);
        var scores = scores(text, pages);
        var documents = new LinkedHashMap<DocumentKey, List<RankedPage>>();
        for (var page : pages) {
            var part = page.part();
            documents.computeIfAbsent(DocumentKey.of(part), _ -> new ArrayList<>()).add(RankedPage.of(part, scoreOf(scores, part)));
        }
        return documents.entrySet().stream().map(document -> new RankedDocument(document.getKey(), document.getValue())).toList();
    }

    // The retrieval returns its parts without their scores, so each part is scored again by the same dense search restricted to its id.
    private Map<String, Double> scores(String text, List<DocumentPage> pages) {
        var pointIdsPerSource = new EnumMap<DocumentSource, List<PointId>>(DocumentSource.class);
        for (var page : pages) {
            pointIdsPerSource.computeIfAbsent(page.part().source(), _ -> new ArrayList<>()).add(page.part().pointId());
        }
        var scores = new HashMap<String, Double>();
        for (var entry : pointIdsPerSource.entrySet()) {
            var pointIds = entry.getValue();
            var filter = new VectorFilter(List.of(new HasId(pointIds)), List.of());
            var query = new VectorQuery(entry.getKey().collection(config), List.of(text), filter, pointIds.size(), null, false,
                    SCORE_PAYLOAD_FIELDS);
            for (var hit : vectorSearch.search(query)) {
                scores.put(hit.id(), hit.score());
            }
        }
        return scores;
    }

    private static double scoreOf(Map<String, Double> scores, Part part) {
        var score = scores.get(part.pointId().toString());
        if (score == null) {
            throw new IllegalStateException("The dense search returned no score for point %s of '%s'"
                    .formatted(part.pointId(), part.documentName()));
        }
        return score;
    }

    /** The source document of a page, in the form the query set names its expected documents. */
    @JsonInclude(NON_NULL)
    record DocumentKey(@NotNull String source, @Nullable String path, @JsonProperty("space_key") @Nullable String spaceKey,
                       @Nullable String title) {

        static DocumentKey of(Part part) {
            return switch (part.source()) {
                case SHAREPOINT -> new DocumentKey(part.source().payloadValue(), "%s%s".formatted(folderPrefix(part.folderPath()),
                        part.attachmentName()), null, null);
                case CONFLUENCE -> new DocumentKey(part.source().payloadValue(), null, part.spaceKey(),
                        part.attachment() ? part.attachmentName() : part.pageTitle());
            };
        }

        private static String folderPrefix(@Nullable String folderPath) {
            return folderPath == null || folderPath.isEmpty() ? "" : "%s/".formatted(folderPath);
        }
    }

    /** A returned page: its number within an attachment (none for a page body chunk), its part, its score and its text. */
    record RankedPage(@JsonProperty("page_number") @Nullable Integer pageNumber, @JsonProperty("part_index") int partIndex, double score,
                      @NotNull String text) {

        static RankedPage of(Part part, double score) {
            return new RankedPage(part.pageNumber(), part.partIndex(), score, part.text());
        }
    }

    record RankedDocument(@NotNull DocumentKey document, @NotNull List<RankedPage> pages) {
        RankedDocument {
            pages = List.copyOf(pages);
        }
    }

    /** The query set of the check: the queries in their order; its description and the reasons of the left-out scenarios are ignored. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record QuerySet(@NotNull List<Query> queries) {
        QuerySet {
            if (queries == null) {
                throw new IllegalArgumentException("The query set has no queries");
            }
            queries = List.copyOf(queries);
        }
    }

    /** A query with the source documents it is expected to find in its top 5, each in the form of a {@link DocumentKey}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Query(@NotNull String id, @NotNull String text, @NotNull QueryScope scope, @NotNull List<Map<String, String>> expected) {
        Query {
            if (id == null || text == null || scope == null) {
                throw new IllegalArgumentException("A query needs an id, a text and a scope, but '%s' lacks one".formatted(id));
            }
            expected = expected == null ? List.of() : List.copyOf(expected);
        }
    }

    /** The scope of a query in the query set's field names; a field it does not know fails the run. */
    record QueryScope(@JsonProperty("space_key") @Nullable String spaceKey, @JsonProperty("page_id") @Nullable String pageId,
                      @JsonProperty("document_name") @Nullable String documentName,
                      @JsonProperty("drive_id") @Nullable String driveId, @JsonProperty("folder_path") @Nullable String folderPath) {

        RetrievalScope toRetrievalScope() {
            return new RetrievalScope(spaceKey, pageId, documentName, driveId, folderPath);
        }
    }
}
