// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
import static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder.responseDefinition;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;

/**
 * Qdrant's REST API, keeping the collections, payload indexes and points written to it: a collection it did not create has the named
 * dense vector of the {@link EmbeddingServiceDouble}, and a search finds only the points of {@link #storePoints}, every one recorded.
 */
public final class QdrantDouble extends WireMockDouble {
    private static final String COLLECTION_PATH = "/collections/([^/]+)";
    private static final String QUERY_BATCH_PATH = COLLECTION_PATH + "/points/query/batch";
    private static final Pattern QUERY_BATCH = Pattern.compile(QUERY_BATCH_PATH);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double STORED_POINT_SCORE = 0.9;

    private final CollectionStore store;

    /** One dense search as it reached Qdrant, with the collection it searched. */
    public record DenseQuery(@NotNull String collection, @NotNull JsonNode search) {

        /** The exact matches the filter requires, by payload key. */
        public @NotNull Map<String, String> mustMatches() {
            var matches = new HashMap<String, String>();
            search.path("filter").path("must").forEach(condition ->
                    matches.put(condition.path("key").asText(), condition.path("match").path("value").asText()));
            return matches;
        }
    }

    public QdrantDouble() {
        this(DYNAMIC_PORT);
    }

    /** Starts the double on the port, for a stack whose services reach Qdrant at a fixed address. */
    public QdrantDouble(int port) {
        this(port, new CollectionStore());
    }

    private QdrantDouble(int port, CollectionStore store) {
        super(port, store);
        this.store = store;
        var stored = aResponse().withTransformers(CollectionStore.NAME);
        server.stubFor(get(urlPathEqualTo("/collections")).willReturn(stored));
        server.stubFor(get(urlPathMatching(COLLECTION_PATH)).willReturn(stored));
        server.stubFor(put(urlPathMatching(COLLECTION_PATH + "(/index|/points)?")).willReturn(stored));
        server.stubFor(post(urlPathMatching(COLLECTION_PATH + "/points(/scroll|/delete|/payload)?")).willReturn(stored));
        server.stubFor(post(urlPathMatching(QUERY_BATCH_PATH)).willReturn(okJson("""
                {"result": [{{#each (jsonPath request.body '$.searches')}}{{#unless @first}}, {{/unless}}{"points": []}{{/each}}], \
                "status": "ok"}""")));
    }

    /** From now on every dense search of the collection finds these payloads, in their order, as points with a score of 0.9. */
    public void storePoints(@NotNull String collection, @NotNull List<Map<String, Object>> payloads) {
        var points = instance.arrayNode();
        for (int index = 0; index < payloads.size(); index++) {
            var point = points.addObject().put("id", index + 1).put("version", 0).put("score", STORED_POINT_SCORE);
            point.set("payload", JSON.valueToTree(payloads.get(index)));
        }
        server.stubFor(post(urlPathEqualTo("/collections/%s/points/query/batch".formatted(collection))).willReturn(okJson("""
                {"result": [{{#each (jsonPath request.body '$.searches')}}{{#unless @first}}, {{/unless}}{"points": %s}{{/each}}], \
                "status": "ok"}""".formatted(points))));
    }

    /**
     * From now on every dense search of the collection finds the points written to it that match the search's filter, in their order,
     * at most the search's limit, each with a score of 0.9.
     */
    public void answerFromStore(@NotNull String collection) {
        server.stubFor(post(urlPathEqualTo("/collections/%s/points/query/batch".formatted(collection)))
                .willReturn(aResponse().withTransformers(CollectionStore.NAME)));
    }

    /** From now on every batch of dense searches fails with the status, and is still recorded. */
    public void failQueries(int status) {
        server.stubFor(post(urlPathMatching(QUERY_BATCH_PATH)).willReturn(aResponse().withStatus(status)));
    }

    /** From now on every batch of dense searches of the collection fails with the status, and is still recorded. */
    public void failQueries(@NotNull String collection, int status) {
        server.stubFor(post(urlPathEqualTo("/collections/%s/points/query/batch".formatted(collection))).atPriority(1)
                .willReturn(aResponse().withStatus(status)));
    }

    /** Every dense search of every batch, in the order they arrived. */
    public @NotNull List<DenseQuery> denseQueries() {
        return requests(postRequestedFor(urlPathMatching(QUERY_BATCH_PATH))).stream().flatMap(QdrantDouble::searchesOf).toList();
    }

    /** The names of the collections that exist in the double, in the order of their creation. */
    public @NotNull List<String> collections() {
        return store.collectionNames();
    }

    /** The configuration a collection was created with: its {@code vectors}, empty for a collection without vectors. */
    public @NotNull JsonNode collectionParams(@NotNull String collection) {
        return store.collection(collection).params().deepCopy();
    }

    /** The payload fields indexed in the collection, in the order of their creation. */
    public @NotNull List<String> payloadIndexes(@NotNull String collection) {
        return List.copyOf(store.collection(collection).indexes());
    }

    /** The points stored in the collection, each with its {@code id}, {@code vector} and {@code payload}, in the order of their writing. */
    public @NotNull List<JsonNode> points(@NotNull String collection) {
        return store.points(collection);
    }

    /** Writes the points into the collection as an upsert through the API would, so a later search of the store finds them. */
    public void upsertPoints(@NotNull String collection, @NotNull List<JsonNode> points) {
        store.upsertPoints(collection, points);
    }

    /** Deletes the collection with its points and indexes, as an operator would between two sync runs. */
    public void deleteCollection(@NotNull String collection) {
        store.delete(collection);
    }

    private static Stream<DenseQuery> searchesOf(LoggedRequest request) {
        var matcher = QUERY_BATCH.matcher(request.getUrl());
        if (!matcher.matches()) {
            throw new IllegalStateException("Not a batch query URL: %s".formatted(request.getUrl()));
        }
        var collection = matcher.group(1);
        return StreamSupport.stream(bodyOf(request).path("searches").spliterator(), false)
                .map(search -> new DenseQuery(collection, search));
    }

    /**
     * The collections of the double, answered in Qdrant's wire shape; like the stack's Qdrant mock, a write to a collection that was
     * never created creates it with the default configuration.
     */
    private static final class CollectionStore implements ResponseDefinitionTransformerV2 {
        static final String NAME = "qdrant-collections";
        private static final Pattern OPERATION =
                Pattern.compile(COLLECTION_PATH + "(/index|/points|/points/scroll|/points/delete|/points/payload|/points/query/batch)?");
        private static final String UPDATED = "{\"result\": {\"operation_id\": 0, \"status\": \"completed\"}, \"status\": \"ok\"}";
        private static final int DEFAULT_SCROLL_LIMIT = 10;
        private static final int CONFLICT = 409;
        private static final int NOT_FOUND = 404;

        private final Map<String, Collection> collections = new LinkedHashMap<>();

        private record Collection(JsonNode params, List<String> indexes, Map<String, ObjectNode> points) {
        }

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public synchronized ResponseDefinition transform(ServeEvent serveEvent) {
            var request = serveEvent.getRequest();
            var path = request.getUrl().split("\\?", 2)[0];
            if (path.equals("/collections")) {
                return listing();
            }
            var operation = OPERATION.matcher(path);
            if (!operation.matches()) {
                return responseDefinition().withStatus(NOT_FOUND).build();
            }
            var name = operation.group(1);
            var method = request.getMethod().getName();
            var route = operation.group(2) == null ? method : "%s %s".formatted(method, operation.group(2));
            return switch (route) {
                case "GET" -> describe(name);
                case "PUT" -> create(name, bodyOf(request));
                case "PUT /index" -> index(name, bodyOf(request));
                case "PUT /points" -> upsert(name, bodyOf(request));
                case "POST /points" -> retrieve(name, bodyOf(request));
                case "POST /points/scroll" -> scroll(name, bodyOf(request));
                case "POST /points/delete" -> delete(name, bodyOf(request));
                case "POST /points/payload" -> setPayload(name, bodyOf(request));
                case "POST /points/query/batch" -> query(name, bodyOf(request));
                default -> responseDefinition().withStatus(NOT_FOUND).build();
            };
        }

        private ResponseDefinition query(String name, JsonNode batch) {
            var points = collections.containsKey(name) ? List.copyOf(collections.get(name).points().values()) : List.<ObjectNode>of();
            var results = instance.arrayNode();
            for (var search : batch.path("searches")) {
                var found = results.addObject().putArray("points");
                var matching = points.stream().filter(point -> matches(point, search.path("filter")))
                        .limit(search.path("limit").asInt(DEFAULT_SCROLL_LIMIT)).toList();
                for (var point : matching) {
                    var scored = found.addObject();
                    scored.set("id", point.path("id"));
                    scored.put("version", 0).put("score", STORED_POINT_SCORE).set("payload", point.path("payload"));
                }
            }
            var body = instance.objectNode().put("status", "ok");
            body.set("result", results);
            return json(body);
        }

        synchronized List<String> collectionNames() {
            return List.copyOf(collections.keySet());
        }

        synchronized Collection collection(String name) {
            var collection = collections.get(name);
            if (collection == null) {
                throw new IllegalStateException("The double has no collection '%s'".formatted(name));
            }
            return collection;
        }

        synchronized List<JsonNode> points(String name) {
            return collection(name).points().values().stream().<JsonNode>map(ObjectNode::deepCopy).toList();
        }

        synchronized void delete(String name) {
            collections.remove(name);
        }

        synchronized void upsertPoints(String name, List<JsonNode> points) {
            var upsert = instance.objectNode();
            upsert.putArray("points").addAll(points);
            upsert(name, upsert);
        }

        private ResponseDefinition listing() {
            var listed = instance.arrayNode();
            collections.keySet().forEach(name -> listed.addObject().put("name", name));
            var body = instance.objectNode().put("status", "ok");
            body.putObject("result").set("collections", listed);
            return json(body);
        }

        private ResponseDefinition describe(String name) {
            var collection = collections.get(name);
            var body = instance.objectNode().put("status", "ok");
            body.putObject("result").putObject("config").set("params", collection == null ? defaultParams() : collection.params());
            return json(body);
        }

        private static JsonNode defaultParams() {
            var params = instance.objectNode();
            params.putObject("vectors").putObject("dense").put("size", EmbeddingServiceDouble.DIMENSION).put("distance", "Cosine");
            return params;
        }

        private ResponseDefinition create(String name, JsonNode creation) {
            if (collections.containsKey(name)) {
                return responseDefinition().withStatus(CONFLICT).withHeader("Content-Type", "application/json")
                        .withBody("{\"status\": {\"error\": \"Wrong input: Collection `%s` already exists!\"}}".formatted(name)).build();
            }
            var params = instance.objectNode();
            params.set("vectors", creation.path("vectors").deepCopy());
            collections.put(name, new Collection(params, new ArrayList<>(), new LinkedHashMap<>()));
            return json(instance.objectNode().put("result", true).put("status", "ok"));
        }

        private Collection existingOrDefault(String name) {
            return collections.computeIfAbsent(name, _ -> new Collection(defaultParams(), new ArrayList<>(), new LinkedHashMap<>()));
        }

        private ResponseDefinition index(String name, JsonNode index) {
            var indexes = existingOrDefault(name).indexes();
            var field = index.path("field_name").asText();
            if (!indexes.contains(field)) {
                indexes.add(field);
            }
            return updated();
        }

        private ResponseDefinition upsert(String name, JsonNode upsert) {
            var points = existingOrDefault(name).points();
            for (var point : upsert.path("points")) {
                points.put(point.path("id").asText(), point.deepCopy());
            }
            return updated();
        }

        private ResponseDefinition retrieve(String name, JsonNode retrieve) {
            var points = collections.containsKey(name) ? collections.get(name).points() : Map.<String, ObjectNode>of();
            var found = instance.arrayNode();
            for (var id : retrieve.path("ids")) {
                var point = points.get(id.asText());
                if (point != null) {
                    var listed = found.addObject();
                    listed.set("id", point.path("id"));
                    listed.set("payload", point.path("payload"));
                }
            }
            var body = instance.objectNode().put("status", "ok");
            body.set("result", found);
            return json(body);
        }

        private ResponseDefinition scroll(String name, JsonNode scroll) {
            var collection = collections.get(name);
            if (collection == null) {
                return responseDefinition().withStatus(NOT_FOUND).build();
            }
            var matching = collection.points().values().stream().filter(point -> matches(point, scroll.path("filter"))).toList();
            int start = startOf(matching, scroll.path("offset"));
            int end = Math.min(start + scroll.path("limit").asInt(DEFAULT_SCROLL_LIMIT), matching.size());
            boolean withPayload = !scroll.path("with_payload").isBoolean() || scroll.path("with_payload").asBoolean();
            var page = instance.arrayNode();
            for (var point : matching.subList(start, end)) {
                var listed = page.addObject();
                listed.set("id", point.path("id"));
                if (withPayload) {
                    listed.set("payload", point.path("payload"));
                }
            }
            var body = instance.objectNode().put("status", "ok");
            var result = body.putObject("result");
            result.set("points", page);
            result.set("next_page_offset", end < matching.size() ? matching.get(end).path("id") : null);
            return json(body);
        }

        private static int startOf(List<ObjectNode> points, JsonNode offset) {
            if (offset.isMissingNode() || offset.isNull()) {
                return 0;
            }
            for (int index = 0; index < points.size(); index++) {
                if (points.get(index).path("id").asText().equals(offset.asText())) {
                    return index;
                }
            }
            return points.size();
        }

        private ResponseDefinition delete(String name, JsonNode deletion) {
            var collection = collections.get(name);
            if (collection != null) {
                selected(collection, deletion).forEach(collection.points()::remove);
            }
            return updated();
        }

        private ResponseDefinition setPayload(String name, JsonNode update) {
            var collection = collections.get(name);
            if (collection != null) {
                for (var id : selected(collection, update)) {
                    collection.points().get(id).withObjectProperty("payload").setAll((ObjectNode) update.path("payload"));
                }
            }
            return updated();
        }

        private static List<String> selected(Collection collection, JsonNode selector) {
            if (selector.has("filter")) {
                return collection.points().entrySet().stream()
                        .filter(entry -> matches(entry.getValue(), selector.path("filter")))
                        .map(Map.Entry::getKey)
                        .toList();
            }
            return StreamSupport.stream(selector.path("points").spliterator(), false)
                    .map(JsonNode::asText)
                    .filter(collection.points()::containsKey)
                    .toList();
        }

        private static boolean matches(JsonNode point, JsonNode filter) {
            for (var condition : filter.path("must")) {
                if (!holds(point, condition)) {
                    return false;
                }
            }
            for (var condition : filter.path("must_not")) {
                if (holds(point, condition)) {
                    return false;
                }
            }
            return true;
        }

        // A condition on an array field holds when one of its elements matches, as in Qdrant.
        private static boolean holds(JsonNode point, JsonNode condition) {
            if (condition.has("has_id")) {
                return elementsOf(condition.path("has_id")).stream().anyMatch(id -> id.asText().equals(point.path("id").asText()));
            }
            var field = point.path("payload").path(condition.path("key").asText());
            var values = field.isArray() ? elementsOf(field) : List.of(field);
            var match = condition.path("match");
            var wanted = match.has("any") ? elementsOf(match.path("any")) : List.of(match.path("value"));
            return values.stream().anyMatch(wanted::contains);
        }

        private static List<JsonNode> elementsOf(JsonNode array) {
            return StreamSupport.stream(array.spliterator(), false).toList();
        }

        private static ResponseDefinition updated() {
            return responseDefinition().withStatus(200).withHeader("Content-Type", "application/json").withBody(UPDATED).build();
        }

        private static ResponseDefinition json(JsonNode body) {
            return responseDefinition().withStatus(200).withHeader("Content-Type", "application/json").withBody(body.toString()).build();
        }
    }
}
