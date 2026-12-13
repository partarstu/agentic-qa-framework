// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.ImmutableList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.vector.RetrievalCheckRunner.Query;
import org.quaia.core.clients.vector.RetrievalCheckRunner.QuerySet;
import org.quaia.core.clients.vector.RetrievalCheckStack.Variables;
import org.quaia.core.integration.ConfluenceDouble;
import org.quaia.core.integration.GraphDouble;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;

import static java.math.RoundingMode.HALF_EVEN;

/**
 * The retrieval check: indexes the stored corpus with the chosen sync job and embedding service on a fresh real Qdrant, runs the query
 * set through the document retrieval and judges the result against the stored reference result; given a running Qdrant and embedding
 * service, it only queries their collections.
 */
final class RetrievalCheck {
    static final String RESULT_FILE = "retrieval_java.json";
    static final String TEXT_DIFFERENCES_FILE = "retrieval_java.text_differences.json";
    static final String VERDICT_FILE = "retrieval_java.verdict.json";
    static final int TOP_K = 5;
    static final double TOP5_KEPT_SHARE = 0.9;
    private static final Logger LOG = LoggerFactory.getLogger(RetrievalCheck.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper SORTED_JSON = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private static final Set<String> OUTPUT_FILES = Set.of(RESULT_FILE, TEXT_DIFFERENCES_FILE, VERDICT_FILE);
    private static final Pattern RUN_LOG = Pattern.compile("run\\d+\\.log");
    private static final int SCORE_DECIMALS = 4;
    private static final String QUERIES_FILE = "queries.json";
    private static final String REFERENCE_FILE = "reference/python.json";
    // The doubles run on this machine; the job's container reaches them, and their downloads' other origin, through the Docker host.
    private static final String DOCKER_HOST = "host.docker.internal";
    private static final String OTHER_ORIGIN_HOST = "retrieval-other-origin";

    private RetrievalCheck() {
    }

    /** The check's settings, read from the environment with their defaults. */
    record Settings(@NotNull String ragSyncImage, @NotNull String embeddingImage, int runs, @NotNull Path outputDirectory,
                    @Nullable String qdrantUrl, @Nullable String embeddingUrl) {
        static final String DEFAULT_RAG_SYNC_IMAGE = "quaia-java-rag-sync:migration";
        static final String DEFAULT_EMBEDDING_IMAGE = "quaia-java-embedding:migration";
        static final int DEFAULT_RUNS = 2;
        static final String DEFAULT_OUTPUT_DIRECTORY = "target/retrieval-check";

        Settings {
            if (runs < 1) {
                throw new IllegalArgumentException("RETRIEVAL_CHECK_RUNS must be at least 1, but is %d".formatted(runs));
            }
            if ((qdrantUrl == null) != (embeddingUrl == null)) {
                throw new IllegalArgumentException(
                        "RETRIEVAL_CHECK_QDRANT_URL and RETRIEVAL_CHECK_EMBEDDING_URL are set together or not at all");
            }
        }

        static @NotNull Settings fromEnvironment(@NotNull Function<String, String> environment) {
            var runs = valueOr(environment, "RETRIEVAL_CHECK_RUNS", String.valueOf(DEFAULT_RUNS));
            int runCount;
            try {
                runCount = Integer.parseInt(runs.strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("RETRIEVAL_CHECK_RUNS is no number: %s".formatted(runs), e);
            }
            return new Settings(valueOr(environment, "RETRIEVAL_CHECK_RAG_SYNC_IMAGE", DEFAULT_RAG_SYNC_IMAGE),
                    valueOr(environment, "RETRIEVAL_CHECK_EMBEDDING_IMAGE", DEFAULT_EMBEDDING_IMAGE), runCount,
                    Path.of(valueOr(environment, "RETRIEVAL_CHECK_OUTPUT_DIR", DEFAULT_OUTPUT_DIRECTORY)),
                    blankToNull(environment.apply("RETRIEVAL_CHECK_QDRANT_URL")),
                    blankToNull(environment.apply("RETRIEVAL_CHECK_EMBEDDING_URL")));
        }

        boolean isQueryOnly() {
            return qdrantUrl != null;
        }

        private static String valueOr(Function<String, String> environment, String name, String fallback) {
            return Objects.requireNonNullElse(blankToNull(environment.apply(name)), fallback);
        }

        private static @Nullable String blankToNull(@Nullable String value) {
            return value == null || value.isBlank() ? null : value.strip();
        }
    }

    /**
     * The comparison with the reference: the queries that lost their top-1 source document, the share that kept their top-5 set, and
     * the page texts that differ, by query and page; it passes with no lost top-1 document and at least 90 % of the top-5 sets kept.
     */
    record Comparison(@NotNull List<String> lostTop1, double top5KeptShare, @NotNull ObjectNode textDifferences) {
        Comparison {
            lostTop1 = List.copyOf(lostTop1);
        }

        boolean passed() {
            return lostTop1.isEmpty() && top5KeptShare >= TOP5_KEPT_SHARE;
        }
    }

    /** What the check found: every problem that fails it, and the comparison with the reference. */
    record Verdict(@NotNull List<String> problems, @NotNull Comparison comparison) {
        Verdict {
            problems = List.copyOf(problems);
        }
    }

    /**
     * Runs the check on the data directory (corpus, checksums, compose file, query set, reference) and writes the first run's result,
     * its text differences and the verdict into the output directory, whose files of an earlier run it removes first.
     *
     * @param environment the agents' own settings the check does not set itself, such as the collection names
     *                    ({@code QDRANT_SHAREPOINT_COLLECTION_NAME}, {@code QDRANT_CONFLUENCE_COLLECTION_NAME}) and {@code QDRANT_API_KEY}
     */
    static @NotNull Verdict run(@NotNull Settings settings, @NotNull Path dataDirectory, @NotNull Function<String, String> environment) {
        removeEarlierOutputs(settings.outputDirectory());
        var queries = readQuerySet(dataDirectory.resolve(QUERIES_FILE)).queries();
        var results = settings.isQueryOnly()
                ? List.of(queryOnly(settings, queries, environment))
                : indexAndQuery(settings, dataDirectory, queries, environment);
        var verdict = judge(queries, readJson(dataDirectory.resolve(REFERENCE_FILE)), results);
        write(settings.outputDirectory(), results.getFirst(), verdict);
        for (var problem : verdict.problems()) {
            LOG.error("Retrieval check: {}", problem);
        }
        LOG.info("Retrieval check: lost top-1 {}, top-{} kept {} (at least {} required), {}.", verdict.comparison().lostTop1(), TOP_K,
                verdict.comparison().top5KeptShare(), TOP5_KEPT_SHARE, verdict.problems().isEmpty() ? "PASSED" : "FAILED");
        return verdict;
    }

    /** Judges the runs: each equal to the first, every query's expected documents in its top 5, and the comparison with the reference. */
    static @NotNull Verdict judge(@NotNull List<Query> queries, @NotNull JsonNode reference, @NotNull List<JsonNode> results) {
        var first = results.getFirst();
        var problems = new ArrayList<String>();
        for (int run = 1; run < results.size(); run++) {
            for (var query : differingQueries(first, results.get(run))) {
                problems.add("run %d differs from run 1 in query %s".formatted(run + 1, query));
            }
        }
        for (var missing : missingExpected(first, queries).entrySet()) {
            problems.add("query %s does not find %s in its top %d".formatted(missing.getKey(), sortedJson(missing.getValue()), TOP_K));
        }
        var comparison = compare(reference, first);
        if (!comparison.lostTop1().isEmpty()) {
            problems.add("queries that lost their top-1 source document: %s".formatted(String.join(", ", comparison.lostTop1())));
        }
        if (comparison.top5KeptShare() < TOP5_KEPT_SHARE) {
            problems.add("only %.0f %% of the queries kept their top-%d set, at least %.0f %% required"
                    .formatted(comparison.top5KeptShare() * 100, TOP_K, TOP5_KEPT_SHARE * 100));
        }
        return new Verdict(problems, comparison);
    }

    /** The queries whose ranked documents or pages differ between two results, their scores compared after rounding to 4 decimals. */
    static @NotNull List<String> differingQueries(@NotNull JsonNode first, @NotNull JsonNode second) {
        var queries = new TreeSet<>(ImmutableList.copyOf(first.fieldNames()));
        queries.addAll(ImmutableList.copyOf(second.fieldNames()));
        return queries.stream().filter(query -> !comparable(documents(first, query)).equals(comparable(documents(second, query)))).toList();
    }

    /** Per query, the expected source documents that are not among its top 5, in the query set's order. */
    static @NotNull Map<String, List<JsonNode>> missingExpected(@NotNull JsonNode result, @NotNull List<Query> queries) {
        var missing = new LinkedHashMap<String, List<JsonNode>>();
        for (var query : queries) {
            var found = topDocuments(documents(result, query.id()));
            var absent = query.expected().stream().<JsonNode>map(JSON::valueToTree).filter(expected -> !found.contains(expected)).toList();
            if (!absent.isEmpty()) {
                missing.put(query.id(), absent);
            }
        }
        return missing;
    }

    /** The comparison of a candidate result with the reference result. */
    static @NotNull Comparison compare(@NotNull JsonNode reference, @NotNull JsonNode candidate) {
        var lostTop1 = new ArrayList<String>();
        int kept = 0;
        var textDifferences = JSON.createObjectNode();
        for (var query : new TreeSet<>(ImmutableList.copyOf(reference.fieldNames()))) {
            var expected = topDocuments(documents(reference, query));
            var actual = topDocuments(documents(candidate, query));
            if (!expected.isEmpty() && (actual.isEmpty() || !actual.getFirst().equals(expected.getFirst()))) {
                lostTop1.add(query);
            }
            if (new HashSet<>(expected).equals(new HashSet<>(actual)) && expected.size() == actual.size()) {
                kept++;
            }
            var changed = changedTexts(pageTexts(documents(reference, query)), pageTexts(documents(candidate, query)));
            if (!changed.isEmpty()) {
                textDifferences.set(query, changed);
            }
        }
        var share = reference.isEmpty() ? 1.0 : (double) kept / reference.size();
        return new Comparison(lostTop1, share, textDifferences);
    }

    private static JsonNode queryOnly(Settings settings, List<Query> queries, Function<String, String> environment) {
        LOG.info("Querying the collections at {} without indexing...", settings.qdrantUrl());
        var config = config(environment, Objects.requireNonNull(settings.qdrantUrl()), Objects.requireNonNull(settings.embeddingUrl()));
        return JSON.valueToTree(RetrievalCheckRunner.of(config).run(queries));
    }

    private static List<JsonNode> indexAndQuery(Settings settings, Path dataDirectory, List<Query> queries,
                                                Function<String, String> environment) {
        var corpus = new RetrievalCorpus(dataDirectory);
        var differences = corpus.differences();
        if (!differences.isEmpty()) {
            throw new IllegalStateException("The corpus differs from %s: %s".formatted(RetrievalCorpus.CHECKSUM_FILE, differences));
        }
        var config = config(environment, "http://127.0.0.1:%d".formatted(RetrievalCheckStack.QDRANT_PORT),
                "http://127.0.0.1:%d".formatted(RetrievalCheckStack.EMBEDDING_PORT));
        var runner = RetrievalCheckRunner.of(config);
        createDirectories(settings.outputDirectory());
        try (var graph = new GraphDouble(RetrievalCorpus.DRIVE_ID); var confluence = new ConfluenceDouble()) {
            graph.answerAs(DOCKER_HOST, OTHER_ORIGIN_HOST);
            confluence.answerAs(DOCKER_HOST, OTHER_ORIGIN_HOST);
            corpus.serveDrive(graph);
            corpus.serveSpaces(confluence);
            var variables = new Variables(settings.embeddingImage(), settings.ragSyncImage(), config.qdrant().sharepointCollectionName(),
                    config.qdrant().confluenceCollectionName(), port(graph.baseUrl()), port(confluence.baseUrl()));
            var results = new ArrayList<JsonNode>();
            for (int run = 1; run <= settings.runs(); run++) {
                var log = settings.outputDirectory().resolve("run%d.log".formatted(run));
                results.add(oneRun(RetrievalCheckStack.onDocker(dataDirectory, variables, log), corpus.spaceKeys(), runner, queries));
            }
            return List.copyOf(results);
        }
    }

    // A fresh stack per run, removed with its volumes also when the run fails.
    static @NotNull JsonNode oneRun(@NotNull RetrievalCheckStack stack, @NotNull List<String> spaceKeys,
                                    @NotNull RetrievalCheckRunner runner, @NotNull List<Query> queries) {
        stack.requireImages();
        try (stack) {
            stack.start();
            stack.runJob(List.of("sharepoint", "--drive-id", RetrievalCorpus.DRIVE_ID));
            for (var spaceKey : spaceKeys) {
                stack.runJob(List.of("confluence", "--space-key", spaceKey));
            }
            return JSON.valueToTree(runner.run(queries));
        }
    }

    /** The agents' configuration of the environment, on the check's Qdrant and embedding service with both sources retrieving. */
    static @NotNull AgentConfig config(@NotNull Function<String, String> environment, @NotNull String qdrantUrl,
                                       @NotNull String embeddingUrl) {
        var checkSettings = Map.of("QDRANT_URL", qdrantUrl, "EMBEDDING_SERVICE_URL", embeddingUrl, "CONFLUENCE_RETRIEVAL_ENABLED", "true",
                "SHAREPOINT_RETRIEVAL_ENABLED", "true");
        return new AgentConfig(name -> checkSettings.containsKey(name) ? checkSettings.get(name) : environment.apply(name));
    }

    private static void removeEarlierOutputs(Path outputDirectory) {
        if (!Files.isDirectory(outputDirectory)) {
            return;
        }
        try (var files = Files.list(outputDirectory)) {
            for (var file : files.filter(RetrievalCheck::isOutputFile).toList()) {
                Files.delete(file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("The earlier outputs in %s could not be removed".formatted(outputDirectory), e);
        }
    }

    private static boolean isOutputFile(Path file) {
        var name = file.getFileName().toString();
        return Files.isRegularFile(file) && (OUTPUT_FILES.contains(name) || RUN_LOG.matcher(name).matches());
    }

    private static List<JsonNode> documents(JsonNode result, String query) {
        return ImmutableList.copyOf(result.path(query).elements());
    }

    private static List<JsonNode> topDocuments(List<JsonNode> documents) {
        return documents.stream().limit(TOP_K).map(document -> document.path("document")).toList();
    }

    private static List<JsonNode> comparable(List<JsonNode> documents) {
        var rounded = new ArrayList<JsonNode>();
        for (var document : documents) {
            var copy = document.deepCopy();
            for (var page : copy.path("pages")) {
                var score = BigDecimal.valueOf(page.path("score").asDouble()).setScale(SCORE_DECIMALS, HALF_EVEN);
                ((ObjectNode) page).put("score", score);
            }
            rounded.add(copy);
        }
        return rounded;
    }

    private static Map<String, String> pageTexts(List<JsonNode> documents) {
        var texts = new TreeMap<String, String>();
        for (var document : documents) {
            for (var page : document.path("pages")) {
                texts.put(pageKey(document.path("document"), page), page.path("text").asText());
            }
        }
        return texts;
    }

    private static String pageKey(JsonNode document, JsonNode page) {
        return sortedJson(List.of(document, page.path("page_number"), page.path("part_index")));
    }

    // The keys of every object sorted, so that a text naming documents never depends on the order their fields were written in.
    private static String sortedJson(Object value) {
        try {
            return SORTED_JSON.writeValueAsString(SORTED_JSON.convertValue(value, Object.class));
        } catch (IOException e) {
            throw new UncheckedIOException("A value of the check could not be written as JSON", e);
        }
    }

    private static ObjectNode changedTexts(Map<String, String> reference, Map<String, String> candidate) {
        var changed = JSON.createObjectNode();
        var keys = new TreeSet<>(reference.keySet());
        keys.addAll(candidate.keySet());
        for (var key : keys) {
            if (!Objects.equals(reference.get(key), candidate.get(key))) {
                var difference = changed.putObject(key);
                difference.put("reference", reference.get(key));
                difference.put("candidate", candidate.get(key));
            }
        }
        return changed;
    }

    static void write(@NotNull Path outputDirectory, @NotNull JsonNode result, @NotNull Verdict verdict) {
        createDirectories(outputDirectory);
        var verdictNode = JSON.createObjectNode();
        verdictNode.put("passed", verdict.problems().isEmpty());
        verdictNode.set("problems", JSON.valueToTree(verdict.problems()));
        verdictNode.set("lostTop1", JSON.valueToTree(verdict.comparison().lostTop1()));
        verdictNode.put("top5KeptShare", verdict.comparison().top5KeptShare());
        try {
            var writer = JSON.writerWithDefaultPrettyPrinter();
            writer.writeValue(outputDirectory.resolve(RESULT_FILE).toFile(), result);
            writer.writeValue(outputDirectory.resolve(TEXT_DIFFERENCES_FILE).toFile(), verdict.comparison().textDifferences());
            writer.writeValue(outputDirectory.resolve(VERDICT_FILE).toFile(), verdictNode);
        } catch (IOException e) {
            throw new UncheckedIOException("The results of the retrieval check could not be written to %s".formatted(outputDirectory), e);
        }
    }

    private static QuerySet readQuerySet(Path file) {
        try {
            return JSON.readValue(file.toFile(), QuerySet.class);
        } catch (IOException e) {
            throw new UncheckedIOException("The query set %s could not be read".formatted(file), e);
        }
    }

    private static JsonNode readJson(Path file) {
        try {
            return JSON.readTree(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("%s could not be read".formatted(file), e);
        }
    }

    private static void createDirectories(Path directory) {
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("The output directory %s could not be created".formatted(directory), e);
        }
    }

    private static int port(String baseUrl) {
        return URI.create(baseUrl).getPort();
    }
}
