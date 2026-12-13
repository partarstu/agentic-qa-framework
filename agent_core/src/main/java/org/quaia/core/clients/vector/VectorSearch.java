// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.langchain4j.data.embedding.Embedding;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.TextEmbedder;
import org.quaia.core.clients.TextEmbedder.TextEmbeddings;
import org.quaia.core.clients.vector.QdrantRestClient.DenseSearch;
import org.quaia.core.clients.vector.QdrantRestClient.PayloadSelection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.function.Supplier;

import static java.util.Comparator.comparingDouble;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toMap;

/**
 * Dense search in the vector collections that the embedding service fills, guarded against collections whose vectors do not fit the
 * embedding model; it is thread-safe.
 */
public final class VectorSearch {
    private static final Logger LOG = LoggerFactory.getLogger(VectorSearch.class);
    private static final int NOT_FOUND = 404;

    private final TextEmbedder embedder;
    private final QdrantRestClient qdrant;
    private final CollectionGuard guard;

    VectorSearch(@NotNull TextEmbedder embedder, @NotNull QdrantRestClient qdrant, @NotNull String metadataCollection) {
        this.embedder = embedder;
        this.qdrant = qdrant;
        this.guard = new CollectionGuard(qdrant, metadataCollection);
    }

    /**
     * Embeds every text of the query, searches the collection with each of them in one batch and returns the best hits across all
     * texts, each point once with its best score, best first.
     *
     * @return no hits when the collection does not exist yet
     * @throws IllegalStateException if the collection's vectors do not fit the embedding model
     */
    public @NotNull List<ScoredPoint> search(@NotNull VectorQuery query) {
        LOG.info("Starting dense search in '{}' with {} query text(s) (limit {})...", query.collection(), query.texts().size(),
                query.limit());
        var embeddings = query.asDocuments() ? embedder.embedDocuments(query.texts()) : embedder.embedQueries(query.texts());
        return emptyIfCollectionIsMissing(query.collection(), () -> searchCollection(query, embeddings));
    }

    private List<ScoredPoint> searchCollection(VectorQuery query, TextEmbeddings embeddings) {
        guard.checkSchema(query.collection(), embeddings.embeddings().getFirst().dimension());
        guard.verifyModelIdentity(query.collection(), embeddings.model());
        var searches = embeddings.embeddings().stream().map(embedding -> denseSearch(query, embedding)).toList();
        return bestPerPoint(qdrant.queryBatch(query.collection(), searches), query.limit());
    }

    /**
     * The payloads of every point of the collection that matches the filter, each with only the named fields.
     *
     * @return no payloads when the collection does not exist yet
     * @throws HttpCallException if Qdrant fails
     */
    public @NotNull List<JsonNode> scrollPayloads(@NotNull String collection, @NotNull VectorFilter filter,
                                                  @NotNull List<String> payloadFields) {
        return emptyIfCollectionIsMissing(collection, () -> qdrant.scrollPayloads(collection, filter, new PayloadSelection(payloadFields)));
    }

    // A collection that does not exist yet holds nothing, which is no failure.
    private static <T> List<T> emptyIfCollectionIsMissing(String collection, Supplier<List<T>> read) {
        try {
            return read.get();
        } catch (HttpCallException e) {
            if (e.statusCode().orElse(0) != NOT_FOUND) {
                throw e;
            }
            LOG.warn("Collection {} does not exist yet in DB.", collection);
            return List.of();
        }
    }

    /**
     * The payload of every point of the collection that matches the filter by point id, with only the named fields, in the order Qdrant
     * answers; a missing node for a point without payload.
     *
     * @throws HttpCallException if the collection does not exist or Qdrant fails
     */
    public @NotNull SequencedMap<PointId, JsonNode> scrollPayloadsById(@NotNull String collection, @NotNull VectorFilter filter,
                                                                      @NotNull List<String> payloadFields) {
        return qdrant.scrollPayloadsById(collection, filter, new PayloadSelection(payloadFields));
    }

    /** The whole payloads of the points that exist and have one, by point id, read in one call. */
    public @NotNull Map<String, JsonNode> retrievePayloads(@NotNull String collection, @NotNull List<String> pointIds) {
        return qdrant.retrievePayloads(collection, pointIds);
    }

    private static DenseSearch denseSearch(VectorQuery query, Embedding embedding) {
        return new DenseSearch(embedding.vector(), CollectionGuard.DENSE_VECTOR, query.filter(), query.limit(), query.scoreThreshold(),
                new PayloadSelection(query.payloadFields()));
    }

    static List<ScoredPoint> bestPerPoint(List<List<ScoredPoint>> hitsPerSearch, int limit) {
        var bestById = hitsPerSearch.stream()
                .flatMap(List::stream)
                .collect(toMap(ScoredPoint::id, identity(), (kept, next) -> next.score() > kept.score() ? next : kept, LinkedHashMap::new));
        return bestById.values().stream().sorted(comparingDouble(ScoredPoint::score).reversed()).limit(limit).toList();
    }

    /** A point found by a vector search: its id, its similarity to the query and its payload. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScoredPoint(@NotNull String id, double score, @NotNull JsonNode payload) {

        public ScoredPoint(@NotNull String id, double score, @Nullable JsonNode payload) {
            this.id = id;
            this.score = score;
            this.payload = payload == null ? JsonNodeFactory.instance.objectNode() : payload;
        }
    }

    /**
     * A dense search in one collection with one or more texts, which are embedded as search queries, or like the stored items when
     * {@code asDocuments} is set (a probe for duplicates).
     *
     * @param scoreThreshold the lowest similarity a hit may have; {@code null} accepts every hit
     * @param payloadFields  the payload fields every hit carries; empty for the whole payload
     */
    public record VectorQuery(@NotNull String collection, @NotNull List<String> texts, @Nullable VectorFilter filter, int limit,
                              @Nullable Double scoreThreshold, boolean asDocuments, @NotNull List<String> payloadFields) {

        /** A search whose hits carry their whole payload. */
        public VectorQuery(@NotNull String collection, @NotNull List<String> texts, @Nullable VectorFilter filter, int limit,
                           @Nullable Double scoreThreshold, boolean asDocuments) {
            this(collection, texts, filter, limit, scoreThreshold, asDocuments, List.of());
        }

        public VectorQuery {
            texts = List.copyOf(texts);
            payloadFields = List.copyOf(payloadFields);
            if (texts.isEmpty()) {
                throw new IllegalArgumentException("A vector search in '%s' needs at least one text".formatted(collection));
            }
            if (limit < 1) {
                throw new IllegalArgumentException("The limit of a vector search must be at least 1, but is %d".formatted(limit));
            }
        }
    }
}
