// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.vector.QdrantRestClient.PointSelector;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.quaia.core.clients.vector.QdrantRestClient.PayloadSelection.WHOLE_PAYLOAD;

/**
 * The records of a payload-only collection (the metadata collection's locks, sync state and outcomes, or the dashboard's state), which
 * carry a payload and no vector, so that no write ever calls the embedding service; the collection is ensured once per instance, so a
 * caller that re-checks it per run takes an instance per run.
 */
public final class MetadataRecords {
    private static final Logger LOG = LoggerFactory.getLogger(MetadataRecords.class);

    private final QdrantRestClient qdrant;
    private final String collection;
    private final PayloadIndexes payloadIndexes;
    private volatile boolean isEnsured;

    MetadataRecords(@NotNull QdrantRestClient qdrant, @NotNull String collection, @NotNull PayloadIndexes payloadIndexes) {
        this.qdrant = qdrant;
        this.collection = collection;
        this.payloadIndexes = payloadIndexes;
    }

    /** The records of the configured metadata collection, on a client of their own. */
    public static @NotNull MetadataRecords ofMetadataCollection(@NotNull AgentConfig config) {
        return ofCollection(config, config.qdrant().metadataCollectionName());
    }

    /** The records of another payload-only collection, on a client of their own. */
    public static @NotNull MetadataRecords ofCollection(@NotNull AgentConfig config, @NotNull String collection) {
        var qdrant = new QdrantRestClient(config.qdrant());
        return new MetadataRecords(qdrant, collection, new PayloadIndexes(qdrant, config.qdrant()));
    }

    /** Creates the metadata collection without vectors when it is missing, and its missing payload indexes; only the first call does it. */
    public void ensureCollection() {
        if (isEnsured) {
            return;
        }
        if (!qdrant.collectionExists(collection) && qdrant.createCollection(collection, Map.of())) {
            LOG.info("Created vectorless metadata collection {}.", collection);
        }
        payloadIndexes.ensure(collection);
        isEnsured = true;
    }

    /** Writes the record's payload, replacing the record with the same id. */
    public void write(@NotNull String recordId, @NotNull Object payload) {
        ensureCollection();
        qdrant.upsertPayload(collection, QdrantRestClient.metadataPointId(recordId), payload);
    }

    /** The record's payload, if the record exists and has one; the collection is created first when it is missing. */
    public @NotNull Optional<JsonNode> read(@NotNull String recordId) {
        ensureCollection();
        return qdrant.retrievePayload(collection, QdrantRestClient.metadataPointId(recordId));
    }

    /** The record's payload, if the collection and the record exist; the collection is never created. */
    public @NotNull Optional<JsonNode> readIfExists(@NotNull String recordId) {
        if (!qdrant.collectionExists(collection)) {
            return Optional.empty();
        }
        return qdrant.retrievePayload(collection, QdrantRestClient.metadataPointId(recordId));
    }

    /** The payloads of every record whose fields hold exactly these values; the collection is created first when it is missing. */
    public @NotNull List<JsonNode> list(@NotNull Map<String, String> fieldValues) {
        ensureCollection();
        var conditions = fieldValues.entrySet().stream()
                .map(field -> new FieldCondition(field.getKey(), new MatchValue(field.getValue())))
                .toList();
        return qdrant.scrollPayloads(collection, new VectorFilter(conditions, List.of()), WHOLE_PAYLOAD).stream()
                .filter(payload -> !payload.isEmpty())
                .toList();
    }

    public void delete(@NotNull String recordId) {
        var pointId = PointId.of(UUID.fromString(QdrantRestClient.metadataPointId(recordId)));
        qdrant.deletePoints(collection, PointSelector.ids(List.of(pointId)));
    }

    /** Deletes every record the filter matches, without ensuring the collection. */
    public void delete(@NotNull VectorFilter filter) {
        qdrant.deletePoints(collection, PointSelector.matching(filter));
    }
}
