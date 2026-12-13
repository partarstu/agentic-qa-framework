// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.JiraIssue;
import org.quaia.core.clients.TextEmbedder;
import org.quaia.core.clients.vector.QdrantRestClient.Point;
import org.quaia.core.clients.vector.QdrantRestClient.PointSelector;
import org.quaia.core.clients.vector.QdrantRestClient.VectorParams;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.quaia.core.clients.vector.CollectionGuard.COSINE;
import static org.quaia.core.clients.vector.CollectionGuard.DENSE_VECTOR;

/**
 * Writes the points of the vector collections, each with the named dense vector of its text, and keeps every collection it writes ensured:
 * created with its payload indexes and checked against the embedding model once per instance, which therefore lives for one run.
 */
public final class VectorIndex {
    private static final Logger LOG = LoggerFactory.getLogger(VectorIndex.class);
    private static final String DIMENSION_PROBE = "test";

    private final TextEmbedder embedder;
    private final QdrantRestClient qdrant;
    private final CollectionGuard guard;
    private final PayloadIndexes payloadIndexes;
    private final int upsertBatchSize;
    private final Set<String> ensuredCollections = ConcurrentHashMap.newKeySet();

    VectorIndex(@NotNull TextEmbedder embedder, @NotNull QdrantRestClient qdrant, @NotNull String metadataCollection,
                @NotNull PayloadIndexes payloadIndexes, int upsertBatchSize) {
        if (upsertBatchSize < 1) {
            throw new IllegalArgumentException("QDRANT_UPSERT_BATCH_SIZE must be at least 1, but is %d".formatted(upsertBatchSize));
        }
        this.embedder = embedder;
        this.qdrant = qdrant;
        this.guard = new CollectionGuard(qdrant, metadataCollection);
        this.payloadIndexes = payloadIndexes;
        this.upsertBatchSize = upsertBatchSize;
    }

    /**
     * Creates the collection with the named dense vector of the embedding model's size and cosine distance and records the model, or
     * checks an existing one against the model, and creates its missing payload indexes; only the first call per collection does it.
     *
     * @throws IllegalStateException if the existing collection's vectors do not fit the embedding model
     */
    public void ensureCollection(@NotNull String collection) {
        if (ensuredCollections.contains(collection)) {
            return;
        }
        boolean exists = qdrant.collectionExists(collection);
        var probe = embedder.embedDocuments(List.of(DIMENSION_PROBE));
        int dimension = probe.embeddings().getFirst().dimension();
        if (exists) {
            guard.checkSchema(collection, dimension);
            payloadIndexes.ensure(collection);
        } else {
            if (qdrant.createCollection(collection, Map.of(DENSE_VECTOR, new VectorParams(dimension, COSINE)))) {
                LOG.info("Created collection {} with a named dense({}) vector.", collection, dimension);
            }
            payloadIndexes.ensure(collection);
            guard.recordModelIdentity(collection, probe.model());
        }
        ensuredCollections.add(collection);
    }

    /**
     * Ensures the collection, then writes the records in batches of the configured size, each batch embedded in one call and checked
     * against the model recorded for the collection.
     *
     * @throws IllegalStateException if the collection's vectors come from another embedding model
     */
    public void upsert(@NotNull String collection, @NotNull List<IndexedRecord> records) {
        upsert(collection, records, () -> {
        });
    }

    /**
     * Upserts the records as {@link #upsert(String, List)} does, running the check before each batch is embedded and written, so a
     * failing check stops the upsert before that batch.
     *
     * @throws IllegalStateException if the collection's vectors come from another embedding model
     */
    public void upsert(@NotNull String collection, @NotNull List<IndexedRecord> records, @NotNull Runnable beforeEachBatch) {
        if (records.isEmpty()) {
            return;
        }
        ensureCollection(collection);
        for (int start = 0; start < records.size(); start += upsertBatchSize) {
            var batch = records.subList(start, Math.min(start + upsertBatchSize, records.size()));
            beforeEachBatch.run();
            var embeddings = embedder.embedDocuments(batch.stream().map(IndexedRecord::text).toList());
            guard.verifyModelIdentity(collection, embeddings.model());
            var points = new ArrayList<Point>(batch.size());
            for (int index = 0; index < batch.size(); index++) {
                var record = batch.get(index);
                points.add(new Point(record.id(), Map.of(DENSE_VECTOR, embeddings.embeddings().get(index).vector()), record.payload()));
            }
            qdrant.upsertPoints(collection, points);
            LOG.info("Upserted batch of {} point(s) to collection {}", points.size(), collection);
        }
    }

    public void deleteByIds(@NotNull String collection, @NotNull List<PointId> ids) {
        qdrant.deletePoints(collection, PointSelector.ids(ids));
        LOG.info("Deleted the points {} from collection {}", ids, collection);
    }

    /** Deletes every point that matches the filter, which may hold an id condition next to its field conditions. */
    public void deleteByFilter(@NotNull String collection, @NotNull VectorFilter filter) {
        qdrant.deletePoints(collection, PointSelector.matching(filter));
        LOG.info("Deleted points matching filter from collection {}", collection);
    }

    /** Sets the payload fields on the points, without embedding anything and keeping their other fields. */
    public void setPayload(@NotNull String collection, @NotNull Map<String, ?> payload, @NotNull List<PointId> ids) {
        qdrant.setPayload(collection, payload, PointSelector.ids(ids));
        LOG.info("Updated payload on {} point(s) in {}", ids.size(), collection);
    }

    /** Sets the payload fields on every point that matches the filter, without embedding anything and keeping their other fields. */
    public void setPayload(@NotNull String collection, @NotNull Map<String, ?> payload, @NotNull VectorFilter filter) {
        qdrant.setPayload(collection, payload, PointSelector.matching(filter));
        LOG.info("Updated payload on filtered point(s) in {}", collection);
    }

    /** Whether a point matches the filter; false when the collection does not exist. */
    public boolean hasPoints(@NotNull String collection, @NotNull VectorFilter filter) {
        return qdrant.collectionExists(collection) && qdrant.hasPoint(collection, filter);
    }

    /** The ids of every point of the project; none when the collection does not exist. */
    public @NotNull List<PointId> scrollIdsByProject(@NotNull String collection, @NotNull String projectKey) {
        if (!qdrant.collectionExists(collection)) {
            return List.of();
        }
        var projectFilter = JiraIssue.projectFilter(projectKey);
        return qdrant.scrollIds(collection, projectFilter);
    }

    /**
     * One point to index: its id, the text whose document embedding becomes its dense vector, and its payload.
     *
     * @param payload any value that Jackson writes as a JSON object
     */
    public record IndexedRecord(@NotNull PointId id, @NotNull String text, @NotNull Object payload) {
    }
}
