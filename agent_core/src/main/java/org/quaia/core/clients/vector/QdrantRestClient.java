// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.toMap;
import static org.quaia.core.clients.HttpCalls.pathSegment;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.putJson;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.core.clients.vector.QdrantRestClient.PayloadSelection.NO_PAYLOAD;

/** The calls of the vector search and the vector writes to Qdrant's REST API; it is thread-safe. */
final class QdrantRestClient {
    private static final Logger LOG = LoggerFactory.getLogger(QdrantRestClient.class);
    // Every call is idempotent (deterministic point ids), so repeating one cannot duplicate data.
    static final RetryPolicy RETRY_POLICY = new RetryPolicy(2, 1_000, 0, 2, 30_000, 500);
    static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(502, 503, 504);
    private static final String API_KEY_HEADER = "api-key";
    private static final String RECORD_ID_NAME = "quaia:%s";
    private static final int SCROLL_PAGE_SIZE = 1000;
    private static final int CONFLICT = 409;
    private static final String KEYWORD_SCHEMA = "keyword";
    private static final String WAIT_FOR_WRITE = "?wait=true";

    private final String baseUrl;
    private final @Nullable String apiKey;
    private final Duration timeout;
    private final RetryPolicy retryPolicy;

    QdrantRestClient(@NotNull QdrantSettings settings) {
        this(settings, RETRY_POLICY);
    }

    QdrantRestClient(@NotNull QdrantSettings settings, @NotNull RetryPolicy retryPolicy) {
        this.baseUrl = settings.url();
        this.apiKey = settings.apiKey().orElse(null);
        this.timeout = settings.timeout();
        this.retryPolicy = retryPolicy;
    }

    /** The point id of a metadata record: a name-based UUID (version 5) of its record id, since Qdrant accepts only UUIDs and integers. */
    static @NotNull String metadataPointId(@NotNull String recordId) {
        return PointId.nameBased(RECORD_ID_NAME.formatted(recordId)).toString();
    }

    /** Whether Qdrant lists the collection. */
    boolean collectionExists(@NotNull String collection) {
        var response = send(authorized("%s/collections".formatted(baseUrl)).GET().build(), policy("collection listing"));
        return readJson(response.body(), CollectionsResponse.class).result().collections().stream()
                .anyMatch(listed -> collection.equals(listed.name()));
    }

    /**
     * Creates the collection with these named vectors, none for a collection that only holds payloads.
     *
     * @return false if the collection already exists, e.g. because it was created concurrently
     */
    boolean createCollection(@NotNull String collection, @NotNull Map<String, VectorParams> vectors) {
        var request = putJson(authorized(collectionUrl(collection, "")), new CreateCollection(vectors)).build();
        if (sendTolerating(CONFLICT, request, policy("creation of %s".formatted(collection)))) {
            return true;
        }
        LOG.info("Collection {} already exists (race condition handled).", collection);
        return false;
    }

    /**
     * Creates a keyword index on the payload field.
     *
     * @return false if the index already exists
     */
    boolean createKeywordIndex(@NotNull String collection, @NotNull String field) {
        var url = collectionUrl(collection, "/index" + WAIT_FOR_WRITE);
        var request = putJson(authorized(url), new CreatePayloadIndex(field, KEYWORD_SCHEMA)).build();
        if (sendTolerating(CONFLICT, request, policy("payload index %s of %s".formatted(field, collection)))) {
            return true;
        }
        LOG.info("Payload index on {} in {} already exists.", field, collection);
        return false;
    }

    private boolean sendTolerating(int toleratedStatus, HttpRequest request, HttpCallPolicy policy) {
        try {
            send(request, policy);
            return true;
        } catch (HttpCallException e) {
            if (e.statusCode().orElse(0) == toleratedStatus) {
                return false;
            }
            throw e;
        }
    }

    /** The vectors a collection is configured with. */
    @NotNull CollectionVectors collectionVectors(@NotNull String collection) {
        var response = send(authorized(collectionUrl(collection, "")).GET().build(), policy("schema read of %s".formatted(collection)));
        var params = readJson(response.body(), JsonNode.class).path("result").path("config").path("params");
        return CollectionVectors.from(params);
    }

    /** Runs the searches in one batch and returns the hits of each, in the order of the searches. */
    @NotNull List<List<ScoredPoint>> queryBatch(@NotNull String collection, @NotNull List<DenseSearch> searches) {
        var url = collectionUrl(collection, "/points/query/batch");
        var policy = policy("dense search in %s".formatted(collection));
        var response = send(postJson(authorized(url), new QueryBatch(searches)).build(), policy);
        return readJson(response.body(), QueryBatchResponse.class).result().stream().map(QueryResponse::points).toList();
    }

    /** The payload of one point, if the point exists and has one. */
    @NotNull Optional<JsonNode> retrievePayload(@NotNull String collection, @NotNull String pointId) {
        return Optional.ofNullable(retrievePayloads(collection, List.of(pointId)).get(pointId));
    }

    /** The payloads of the points that exist and have one, by point id, in one read. */
    @NotNull Map<String, JsonNode> retrievePayloads(@NotNull String collection, @NotNull List<String> pointIds) {
        var url = collectionUrl(collection, "/points");
        var response = send(postJson(authorized(url), new Retrieve(pointIds, PayloadSelection.WHOLE_PAYLOAD)).build(),
                policy("read of %d point(s) in %s".formatted(pointIds.size(), collection)));
        var payloads = new LinkedHashMap<String, JsonNode>();
        for (var point : readJson(response.body(), RetrieveResponse.class).result()) {
            if (point.payload() != null && !point.payload().isEmpty()) {
                payloads.put(point.id().asText(), point.payload());
            }
        }
        return payloads;
    }

    /** The payloads of every point that matches the filter, read page by page with the selected fields. */
    @NotNull List<JsonNode> scrollPayloads(@NotNull String collection, @NotNull VectorFilter filter, @NotNull PayloadSelection selection) {
        return scroll(collection, filter, selection, SCROLL_PAGE_SIZE, true).stream()
                .map(RetrievedPoint::payload)
                .filter(Objects::nonNull)
                .toList();
    }

    /** The payload of every point matching the filter by point id, read page by page with the selected fields; missing if it has none. */
    @NotNull SequencedMap<PointId, JsonNode> scrollPayloadsById(@NotNull String collection, @NotNull VectorFilter filter,
                                                               @NotNull PayloadSelection selection) {
        var payloads = new LinkedHashMap<PointId, JsonNode>();
        for (var point : scroll(collection, filter, selection, SCROLL_PAGE_SIZE, true)) {
            payloads.put(PointId.fromJson(point.id()), requireNonNullElse(point.payload(), MissingNode.getInstance()));
        }
        return payloads;
    }

    /** The ids of every point that matches the filter, read page by page without payloads. */
    @NotNull List<PointId> scrollIds(@NotNull String collection, @NotNull VectorFilter filter) {
        return scroll(collection, filter, NO_PAYLOAD, SCROLL_PAGE_SIZE, true).stream().map(point -> PointId.fromJson(point.id())).toList();
    }

    /** Whether at least one point matches the filter, read as one point without payload. */
    boolean hasPoint(@NotNull String collection, @NotNull VectorFilter filter) {
        return !scroll(collection, filter, NO_PAYLOAD, 1, false).isEmpty();
    }

    private List<RetrievedPoint> scroll(String collection, VectorFilter filter, PayloadSelection selection, int pageSize,
                                        boolean toLastPage) {
        var url = collectionUrl(collection, "/points/scroll");
        var policy = policy("scroll of %s".formatted(collection));
        var points = new ArrayList<RetrievedPoint>();
        JsonNode offset = null;
        do {
            var request = new Scroll(filter, pageSize, offset, selection, false);
            var page = readJson(send(postJson(authorized(url), request).build(), policy).body(), ScrollResponse.class).result();
            points.addAll(page.points());
            offset = page.nextPageOffset();
        } while (toLastPage && offset != null && !offset.isNull());
        return points;
    }

    /** Writes a point without vectors that only carries the payload, replacing a point with the same id. */
    void upsertPayload(@NotNull String collection, @NotNull String pointId, @NotNull Object payload) {
        upsertPoints(collection, List.of(new Point(PointId.of(UUID.fromString(pointId)), Map.of(), payload)));
    }

    /** Writes the points, replacing the points with the same ids, and waits until the write is applied. */
    void upsertPoints(@NotNull String collection, @NotNull List<Point> points) {
        var url = collectionUrl(collection, "/points" + WAIT_FOR_WRITE);
        var policy = policy("write of %d point(s) in %s".formatted(points.size(), collection));
        send(putJson(authorized(url), new Upsert(points)).build(), policy);
    }

    /** Deletes the selected points and waits until the deletion is applied. */
    void deletePoints(@NotNull String collection, @NotNull PointSelector selector) {
        var url = collectionUrl(collection, "/points/delete" + WAIT_FOR_WRITE);
        send(postJson(authorized(url), selector).build(), policy("deletion in %s".formatted(collection)));
    }

    /** Sets the payload fields on the selected points, keeping their vectors and other fields, and waits until the update is applied. */
    void setPayload(@NotNull String collection, @NotNull Map<String, ?> payload, @NotNull PointSelector selector) {
        var url = collectionUrl(collection, "/points/payload" + WAIT_FOR_WRITE);
        var update = new PayloadUpdate(payload, selector.points(), selector.filter());
        send(postJson(authorized(url), update).build(), policy("payload update in %s".formatted(collection)));
    }

    private String collectionUrl(String collection, String subPath) {
        return "%s/collections/%s%s".formatted(baseUrl, pathSegment(collection), subPath);
    }

    private HttpRequest.Builder authorized(String url) {
        var request = request(url, timeout);
        return apiKey == null ? request : request.header(API_KEY_HEADER, apiKey);
    }

    private HttpCallPolicy policy(String operation) {
        return new HttpCallPolicy("Qdrant (%s)".formatted(operation), retryPolicy, RETRYABLE_STATUS_CODES, false, true);
    }

    /**
     * The named dense vectors of a collection with their size and distance, and the names of its sparse vectors.
     *
     * @param dense empty when the collection has a single unnamed vector
     */
    record CollectionVectors(@NotNull Map<String, VectorParams> dense, @NotNull Set<String> sparse) {

        CollectionVectors {
            dense = Map.copyOf(dense);
            sparse = Set.copyOf(sparse);
        }

        static CollectionVectors from(JsonNode params) {
            var sparse = new TreeSet<String>();
            params.path("sparse_vectors").fieldNames().forEachRemaining(sparse::add);
            return new CollectionVectors(namedVectors(params.path("vectors")), sparse);
        }

        // A single unnamed vector is configured as one object holding its own size, not as a map of names.
        private static Map<String, VectorParams> namedVectors(JsonNode vectors) {
            if (!vectors.isObject() || vectors.has("size")) {
                return Map.of();
            }
            return vectors.properties().stream().collect(toMap(Map.Entry::getKey, entry -> VectorParams.from(entry.getValue())));
        }
    }

    record VectorParams(int size, @NotNull String distance) {

        static VectorParams from(JsonNode params) {
            return new VectorParams(params.path("size").asInt(), params.path("distance").asText());
        }
    }

    /** A point to write: its id, its vectors by name (none for a payload-only point) and its payload. */
    record Point(@NotNull PointId id, @NotNull Map<String, float[]> vector, @NotNull Object payload) {
    }

    /** The points a deletion or payload update applies to: these ids, or every point that matches the filter. */
    @JsonInclude(NON_NULL)
    record PointSelector(@Nullable List<PointId> points, @Nullable VectorFilter filter) {

        static PointSelector ids(@NotNull List<PointId> ids) {
            return new PointSelector(List.copyOf(ids), null);
        }

        static PointSelector matching(@NotNull VectorFilter filter) {
            return new PointSelector(null, filter);
        }
    }

    @JsonInclude(NON_NULL)
    record DenseSearch(float @NotNull [] query, @NotNull String using, @Nullable VectorFilter filter, int limit,
                       @JsonProperty("score_threshold") @Nullable Double scoreThreshold,
                       @JsonProperty("with_payload") @NotNull PayloadSelection withPayload) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CollectionsResponse(CollectionList result) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CollectionList(List<ListedCollection> collections) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ListedCollection(String name) {
    }

    private record CreateCollection(Map<String, VectorParams> vectors) {
    }

    private record CreatePayloadIndex(@JsonProperty("field_name") String fieldName, @JsonProperty("field_schema") String fieldSchema) {
    }

    private record QueryBatch(List<DenseSearch> searches) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record QueryBatchResponse(List<QueryResponse> result) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record QueryResponse(List<ScoredPoint> points) {
    }

    private record Retrieve(List<String> ids, @JsonProperty("with_payload") PayloadSelection withPayload) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RetrieveResponse(List<RetrievedPoint> result) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RetrievedPoint(JsonNode id, @Nullable JsonNode payload) {
    }

    @JsonInclude(NON_NULL)
    private record Scroll(VectorFilter filter, int limit, @Nullable JsonNode offset,
                          @JsonProperty("with_payload") PayloadSelection withPayload, @JsonProperty("with_vector") boolean withVector) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ScrollResponse(ScrollPage result) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ScrollPage(List<RetrievedPoint> points, @JsonProperty("next_page_offset") @Nullable JsonNode nextPageOffset) {
    }

    private record Upsert(List<Point> points) {
    }

    @JsonInclude(NON_NULL)
    private record PayloadUpdate(Map<String, ?> payload, @Nullable List<PointId> points, @Nullable VectorFilter filter) {
    }

    /** The payload fields a Qdrant read returns: none, or every field when none is named. */
    record PayloadSelection(@NotNull List<String> fields, boolean returnsPayload) {
        static final PayloadSelection WHOLE_PAYLOAD = new PayloadSelection(List.of());
        static final PayloadSelection NO_PAYLOAD = new PayloadSelection(List.of(), false);

        PayloadSelection {
            fields = List.copyOf(fields);
        }

        PayloadSelection(@NotNull List<String> fields) {
            this(fields, true);
        }

        @JsonValue
        Object withPayload() {
            if (!returnsPayload) {
                return Boolean.FALSE;
            }
            return fields.isEmpty() ? Boolean.TRUE : Map.of("include", fields);
        }
    }
}
