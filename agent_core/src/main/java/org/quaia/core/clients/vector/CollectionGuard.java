// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.vector.QdrantRestClient.CollectionVectors;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static java.util.stream.Collectors.joining;

/**
 * Keeps the reads and writes of a vector collection to vectors that fit the embedding model: its schema is checked once per guard, and
 * the model that wrote its vectors is recorded in the metadata collection; it is thread-safe.
 */
final class CollectionGuard {
    static final String DENSE_VECTOR = "dense";
    static final String COSINE = "Cosine";
    private static final String MODEL_IDENTITY_KIND = "model-identity";

    private final QdrantRestClient qdrant;
    private final String metadataCollection;
    private final Set<String> checkedCollections = ConcurrentHashMap.newKeySet();

    CollectionGuard(@NotNull QdrantRestClient qdrant, @NotNull String metadataCollection) {
        this.qdrant = qdrant;
        this.metadataCollection = metadataCollection;
    }

    /**
     * Checks, the first time this guard sees the collection, that it has the named dense vector of the dimension with cosine distance
     * and no sparse vector.
     *
     * @throws IllegalStateException naming the collection, the expected mode and every problem, if the vectors do not fit
     */
    void checkSchema(@NotNull String collection, int dimension) {
        if (checkedCollections.contains(collection)) {
            return;
        }
        var problems = schemaProblems(qdrant.collectionVectors(collection), dimension);
        if (!problems.isEmpty()) {
            throw new IllegalStateException(("Collection '%s' does not match the active embedding mode (named dense vector '%s' " +
                    "of size %d with cosine distance only): %s. Recreate the collection and resync its source to migrate.")
                    .formatted(collection, DENSE_VECTOR, dimension, String.join("; ", problems)));
        }
        checkedCollections.add(collection);
    }

    static List<String> schemaProblems(CollectionVectors vectors, int dimension) {
        var problems = new ArrayList<String>();
        var dense = vectors.dense().get(DENSE_VECTOR);
        if (dense == null) {
            problems.add("the named dense vector '%s' is missing".formatted(DENSE_VECTOR));
        } else {
            if (dense.size() != dimension) {
                problems.add("the dense vector has size %d instead of %d".formatted(dense.size(), dimension));
            }
            if (!COSINE.equals(dense.distance())) {
                problems.add("the dense vector uses %s distance instead of cosine".formatted(dense.distance()));
            }
        }
        if (!vectors.sparse().isEmpty()) {
            var names = vectors.sparse().stream().sorted().map("'%s'"::formatted).collect(joining(", ", "[", "]"));
            problems.add("it still has the sparse vector(s) %s of the former hybrid mode".formatted(names));
        }
        return problems;
    }

    /**
     * Checks that the collection's vectors come from the model; a collection with no recorded model is claimed for it.
     *
     * @throws IllegalStateException if another model is recorded for the collection
     */
    void verifyModelIdentity(@NotNull String collection, @NotNull String model) {
        if (metadataCollection.equals(collection)) {
            return;
        }
        var stored = qdrant.retrievePayload(metadataCollection, modelIdentityPointId(collection))
                .map(payload -> payload.path("model"))
                .filter(JsonNode::isTextual)
                .map(JsonNode::asText);
        if (stored.isEmpty()) {
            recordModelIdentity(collection, model);
        } else if (!stored.get().equals(model)) {
            throw new IllegalStateException(("Collection '%s' holds vectors from model '%s', but the embedding service now uses '%s'. " +
                    "Recreate the collection and reset its sync state to re-ingest.").formatted(collection, stored.get(), model));
        }
    }

    /** Records the model as the one that wrote the collection's vectors. */
    void recordModelIdentity(@NotNull String collection, @NotNull String model) {
        if (!metadataCollection.equals(collection)) {
            var identity = new ModelIdentity(MODEL_IDENTITY_KIND, collection, model);
            qdrant.upsertPayload(metadataCollection, modelIdentityPointId(collection), identity);
        }
    }

    private static String modelIdentityPointId(String collection) {
        return QdrantRestClient.metadataPointId("model-identity-%s".formatted(collection));
    }

    private record ModelIdentity(String kind, String collection, String model) {
    }
}
