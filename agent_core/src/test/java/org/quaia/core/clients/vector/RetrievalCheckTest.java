// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.clients.vector.RetrievalCheck.Comparison;
import org.quaia.core.clients.vector.RetrievalCheck.Settings;
import org.quaia.core.clients.vector.RetrievalCheck.Verdict;
import org.quaia.core.clients.vector.RetrievalCheckRunner.Query;
import org.quaia.core.clients.vector.RetrievalCheckRunner.QueryScope;
import org.quaia.core.clients.vector.RetrievalCheckRunner.QuerySet;
import org.quaia.core.clients.vector.RetrievalCheckStack.Variables;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.integration.EmbeddingServiceDouble;
import org.quaia.core.integration.QdrantDouble;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.TestAgentConfigs.withEnvironment;

class RetrievalCheckTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> V2 = Map.of("source", "sharepoint", "path", "Specs/FEH_Payments_Spec_v2.pdf");
    private static final Map<String, String> V1 = Map.of("source", "sharepoint", "path",
            "Specs/Archive/FEH_Payments_Spec_v1_DEPRECATED.pdf");
    private static final Map<String, String> PAGE = Map.of("source", "confluence", "space_key", "HARNESSDOC", "title",
            "Password Reset Requirements");
    private static final QueryScope UNSCOPED = new QueryScope(null, null, null, null, null);

    @TempDir
    private Path directory;

    // The gate itself: it needs Docker and the chosen images, so the default build never runs it.
    @Test
    @Tag("retrieval")
    @Timeout(value = 30, unit = MINUTES)
    void retrievalCheck_shouldIndexAndQueryTheCorpus_withEqualRunsTheExpectedDocumentsAndTheReferenceKept()
            throws URISyntaxException {
        var verdict = RetrievalCheck.run(Settings.fromEnvironment(System::getenv), dataDirectory(), System::getenv);

        assertThat(verdict.problems()).isEmpty();
    }

    @Test
    void storedData_shouldHoldAQuerySetWhoseQueriesAllHaveAReferenceResult() throws URISyntaxException, IOException {
        var queries = JSON.readValue(dataDirectory().resolve("queries.json").toFile(), QuerySet.class).queries();
        var reference = JSON.readTree(dataDirectory().resolve("reference/python.json").toFile());

        assertThat(queries).isNotEmpty().allSatisfy(query -> assertThat(reference.has(query.id())).as(query.id()).isTrue());
        assertThat(RetrievalCheck.judge(queries, reference, List.of(reference)).problems()).isEmpty();
    }

    @Nested
    class SettingsTests {

        @Test
        void fromEnvironment_shouldDefaultToTheJavaImagesTwoRunsAndTheModulesTargetDirectory_withoutQueryOnly() {
            var settings = Settings.fromEnvironment(_ -> null);

            assertThat(settings).isEqualTo(new Settings("quaia-java-rag-sync:migration", "quaia-java-embedding:migration", 2,
                    Path.of("target/retrieval-check"), null, null));
            assertThat(settings.isQueryOnly()).isFalse();
        }

        @Test
        void fromEnvironment_shouldReadEverySettingFromItsVariable_andTreatABlankOneAsUnset() {
            var settings = Settings.fromEnvironment(environment(Map.of("RETRIEVAL_CHECK_RAG_SYNC_IMAGE", "sync:2",
                    "RETRIEVAL_CHECK_EMBEDDING_IMAGE", " ", "RETRIEVAL_CHECK_RUNS", " 3 ", "RETRIEVAL_CHECK_OUTPUT_DIR", "out",
                    "RETRIEVAL_CHECK_QDRANT_URL", "https://qdrant.example", "RETRIEVAL_CHECK_EMBEDDING_URL", "https://embedding.example")));

            assertThat(settings).isEqualTo(new Settings("sync:2", "quaia-java-embedding:migration", 3, Path.of("out"),
                    "https://qdrant.example", "https://embedding.example"));
            assertThat(settings.isQueryOnly()).isTrue();
        }

        @Test
        void fromEnvironment_shouldRefuseARunCountThatIsNoNumberOrBelowOne() {
            assertThatThrownBy(() -> Settings.fromEnvironment(environment(Map.of("RETRIEVAL_CHECK_RUNS", "two"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("RETRIEVAL_CHECK_RUNS is no number: two");
            assertThatThrownBy(() -> Settings.fromEnvironment(environment(Map.of("RETRIEVAL_CHECK_RUNS", "0"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("RETRIEVAL_CHECK_RUNS must be at least 1, but is 0");
        }

        @Test
        void fromEnvironment_shouldRefuseOnlyOneOfTheQueryOnlyUrls() {
            for (var variable : List.of("RETRIEVAL_CHECK_QDRANT_URL", "RETRIEVAL_CHECK_EMBEDDING_URL")) {
                assertThatThrownBy(() -> Settings.fromEnvironment(environment(Map.of(variable, "http://localhost:1"))))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("RETRIEVAL_CHECK_QDRANT_URL and RETRIEVAL_CHECK_EMBEDDING_URL are set together or not at all");
            }
        }
    }

    @Nested
    class JudgeTests {

        @Test
        void judge_shouldFindNoProblem_whenTheRunsAreEqualToFourDecimalsAndFindTheExpectedDocumentsOfTheReference() {
            var reference = result(Map.of("R1", List.of(document(V2, 4, 0.812341, "limit 2,500 EUR"))));
            var second = result(Map.of("R1", List.of(document(V2, 4, 0.812339, "limit 2,500 EUR"))));

            var verdict = RetrievalCheck.judge(List.of(query("R1", List.of(V2))), reference, List.of(reference, second));

            assertThat(verdict.problems()).isEmpty();
            assertThat(verdict.comparison().passed()).isTrue();
        }

        @Test
        void judge_shouldNameEveryQueryInWhichALaterRunDiffers() {
            var first = result(Map.of("R1", List.of(document(V2, 4, 0.81, "a")), "R2", List.of(document(V1, 1, 0.7, "b"))));
            var second = result(Map.of("R1", List.of(document(V2, 4, 0.8102, "a")), "R2", List.of(document(V1, 1, 0.7, "changed"))));

            var verdict = RetrievalCheck.judge(List.of(), first, List.of(first, first, second));

            assertThat(verdict.problems()).containsExactly("run 3 differs from run 1 in query R1", "run 3 differs from run 1 in query R2");
        }

        @Test
        void judge_shouldNameAnExpectedDocumentOutsideTheTopFive() {
            var filler = IntStream.range(0, 5).mapToObj(number -> document(Map.of("source", "sharepoint", "path", "Edge/%d.txt"
                    .formatted(number)), 1, 0.7, "x")).toList();
            var documents = new ArrayList<JsonNode>();
            documents.add(document(V1, 1, 0.9, "b"));
            documents.addAll(filler);
            documents.add(document(V2, 4, 0.65, "a"));
            var result = result(Map.of("R2", documents));

            var verdict = RetrievalCheck.judge(List.of(query("R2", List.of(V1, V2))), result, List.of(result));

            assertThat(verdict.problems()).containsExactly(
                    "query R2 does not find [{\"path\":\"Specs/FEH_Payments_Spec_v2.pdf\",\"source\":\"sharepoint\"}] in its top 5");
        }

        @Test
        void judge_shouldFail_whenAQueryLostItsTopOneDocumentOrTooFewKeptTheirTopFiveSet() {
            var reference = result(Map.of("R1", List.of(document(V2, 4, 0.81, "a"), document(V1, 1, 0.7, "b")),
                    "R2", List.of(document(PAGE, 0, 0.8, "page"))));
            var candidate = result(Map.of("R1", List.of(document(V1, 1, 0.7, "b"), document(V2, 4, 0.81, "a")),
                    "R2", List.of(document(V1, 1, 0.8, "b"))));

            var verdict = RetrievalCheck.judge(List.of(), reference, List.of(candidate));

            assertThat(verdict.problems()).containsExactly("queries that lost their top-1 source document: R1, R2",
                    "only 50 % of the queries kept their top-5 set, at least 90 % required");
        }

        @Test
        void compare_shouldPassWithNinetyPercentOfKeptTopFiveSets_andFailWithLess() {
            var queries = new LinkedHashMap<String, List<JsonNode>>();
            for (int number = 0; number < 10; number++) {
                queries.put("Q%d".formatted(number), List.of(document(V2, 4, 0.8, "a"), document(V1, 1, 0.7, "b")));
            }
            var reference = result(queries);
            queries.put("Q9", List.of(document(V2, 4, 0.8, "a"), document(PAGE, 0, 0.6, "c")));
            var oneChanged = RetrievalCheck.compare(reference, result(queries));
            queries.put("Q8", List.of(document(V2, 4, 0.8, "a")));
            var twoChanged = RetrievalCheck.compare(reference, result(queries));

            assertThat(oneChanged.top5KeptShare()).isEqualTo(0.9);
            assertThat(oneChanged.passed()).isTrue();
            assertThat(twoChanged.top5KeptShare()).isEqualTo(0.8);
            assertThat(twoChanged.passed()).isFalse();
        }

        @Test
        void compare_shouldListThePageTextsThatDifferByQueryAndPage() {
            var reference = result(Map.of("R1", List.of(document(V2, 4, 0.81, "limit 2,500 EUR"), document(V1, 5, 0.7, "dual approval"))));
            var candidate = result(Map.of("R1", List.of(document(V2, 4, 0.83, "limit 2.500 EUR"), document(V1, 6, 0.69, "window"))));

            var differences = RetrievalCheck.compare(reference, candidate).textDifferences().path("R1");

            assertThat(differences.size()).isEqualTo(3);
            var v2Page = differences.path("[{\"path\":\"Specs/FEH_Payments_Spec_v2.pdf\",\"source\":\"sharepoint\"},4,0]");
            assertThat(v2Page.path("reference").asText()).isEqualTo("limit 2,500 EUR");
            assertThat(v2Page.path("candidate").asText()).isEqualTo("limit 2.500 EUR");
        }

        @Test
        void compare_shouldCountAQueryWithoutReferenceDocumentsAsKeptAndNotLost() {
            var reference = result(Map.of("R9", List.of()));

            var comparison = RetrievalCheck.compare(reference, result(Map.of()));

            assertThat(comparison).isEqualTo(new Comparison(List.of(), 1.0, JSON.createObjectNode()));
        }
    }

    @Nested
    class RunTests {
        private static final String SHAREPOINT_COLLECTION = "sharepoint_check_v9";
        private static final String CONFLUENCE_COLLECTION = "confluence_check_v9";
        private final QdrantDouble qdrant = new QdrantDouble();
        private final EmbeddingServiceDouble embeddingService = new EmbeddingServiceDouble();
        private final HttpClient http = HttpClient.newHttpClient();

        @AfterEach
        void stopDoubles() {
            qdrant.close();
            embeddingService.close();
            http.close();
        }

        @Test
        void run_shouldOnlyQueryTheGivenServicesCollectionsOnce_andWriteAPassingVerdict_inQueryOnlyMode() throws Exception {
            var data = dataWithReference(V2);
            storeSharePointPage("Specs", "FEH_Payments_Spec_v2.pdf", "refund limit");

            var verdict = RetrievalCheck.run(queryOnlySettings(), data, checkEnvironment());

            assertThat(verdict.problems()).isEmpty();
            assertThat(qdrant.denseQueries()).extracting(QdrantDouble.DenseQuery::collection)
                    .contains(SHAREPOINT_COLLECTION, CONFLUENCE_COLLECTION)
                    .allMatch(collection -> collection.equals(SHAREPOINT_COLLECTION) || collection.equals(CONFLUENCE_COLLECTION));
            assertThat(embeddingService.embeddingCalls(EmbeddingServiceDouble.QUERY_ENDPOINT)).isNotEmpty()
                    .allSatisfy(texts -> assertThat(texts).containsExactly("query R1"));
            var result = JSON.readTree(output().resolve("retrieval_java.json").toFile());
            assertThat(result.path("R1").get(0).path("document")).isEqualTo(JSON.valueToTree(V2));
            assertThat(result.path("R1").get(0).path("pages").get(0).path("score").asDouble()).isEqualTo(0.9);
            assertThat(JSON.readTree(output().resolve("retrieval_java.verdict.json").toFile()).path("passed").asBoolean()).isTrue();
        }

        @Test
        void run_shouldWriteAFailingVerdict_whenTheResultLostTheReferencesTopOneDocument() throws Exception {
            var data = dataWithReference(V1);
            storeSharePointPage("Specs", "FEH_Payments_Spec_v2.pdf", "refund limit");

            var verdict = RetrievalCheck.run(queryOnlySettings(), data, checkEnvironment());

            assertThat(verdict.problems()).contains("queries that lost their top-1 source document: R1");
            var written = JSON.readTree(output().resolve("retrieval_java.verdict.json").toFile());
            assertThat(written.path("passed").asBoolean()).isFalse();
            assertThat(written.path("lostTop1")).containsExactly(JSON.valueToTree("R1"));
        }

        @Test
        void run_shouldStopBeforeServingTheCorpus_whenItDiffersFromItsChecksums_andLeaveNoOutputOfAnEarlierRun() throws Exception {
            var data = copyOfStoredData();
            Files.writeString(data.resolve("corpus/sharepoint/FEH_Glossary.md"), "changed", UTF_8);
            Files.createDirectories(output());
            var staleFiles = List.of("retrieval_java.json", "retrieval_java.text_differences.json", "retrieval_java.verdict.json",
                    "run1.log");
            for (var stale : staleFiles) {
                Files.writeString(output().resolve(stale), "{\"passed\": true}", UTF_8);
            }
            Files.writeString(output().resolve("notes.md"), "kept", UTF_8);
            var settings = new Settings("sync:1", "embedding:1", 1, output(), null, null);

            assertThatThrownBy(() -> RetrievalCheck.run(settings, data, checkEnvironment()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("The corpus differs from corpus.sha256: [changed: corpus/sharepoint/FEH_Glossary.md]");
            try (var files = Files.list(output())) {
                assertThat(files.map(file -> file.getFileName().toString())).containsExactly("notes.md");
            }
        }

        @Test
        void config_shouldTakeTheCollectionsAndTheQdrantKeyFromTheEnvironment_andTheUrlsAndBothSourcesFromTheCheck() {
            var config = RetrievalCheck.config(environment(Map.of("QDRANT_URL", "http://ignored:1", "QDRANT_API_KEY", "check-key",
                    "QDRANT_SHAREPOINT_COLLECTION_NAME", SHAREPOINT_COLLECTION, "CONFLUENCE_RETRIEVAL_ENABLED", "false")),
                    "http://qdrant.check:6333", "http://embedding.check:8080");

            assertThat(config.qdrant().url()).isEqualTo("http://qdrant.check:6333");
            assertThat(config.qdrant().apiKey()).contains("check-key");
            assertThat(config.qdrant().sharepointCollectionName()).isEqualTo(SHAREPOINT_COLLECTION);
            assertThat(config.documentRetrieval().confluenceEnabled()).isTrue();
            assertThat(config.documentRetrieval().sharepointEnabled()).isTrue();
        }

        private Settings queryOnlySettings() {
            return new Settings("sync:1", "embedding:1", 1, output(), qdrant.baseUrl(), embeddingService.baseUrl());
        }

        private Function<String, String> checkEnvironment() {
            return environment(Map.of("QDRANT_SHAREPOINT_COLLECTION_NAME", SHAREPOINT_COLLECTION,
                    "QDRANT_CONFLUENCE_COLLECTION_NAME", CONFLUENCE_COLLECTION));
        }

        private Path output() {
            return directory.resolve("out");
        }

        private Path dataWithReference(Map<String, String> referenceTop1) throws IOException {
            var data = Files.createDirectories(directory.resolve("data/reference"));
            var querySet = """
                    {"queries": [{"id": "R1", "text": "query R1", "scope": {}, "expected": [%s]}]}""";
            Files.writeString(directory.resolve("data/queries.json"), querySet.formatted(JSON.writeValueAsString(V2)), UTF_8);
            var reference = result(Map.of("R1", List.of(document(referenceTop1, 1, 0.9, "refund limit"))));
            Files.writeString(data.resolve("python.json"), JSON.writeValueAsString(reference), UTF_8);
            qdrant.answerFromStore(SHAREPOINT_COLLECTION);
            qdrant.answerFromStore(CONFLUENCE_COLLECTION);
            return directory.resolve("data");
        }

        private void storeSharePointPage(String folder, String fileName, String text) throws Exception {
            var payload = JSON.createObjectNode()
                    .put("source", "sharepoint").put("spaceKey", "").put("pageId", "").put("pageTitle", fileName)
                    .put("driveId", RetrievalCorpus.DRIVE_ID).put("folderPath", folder).put("attachmentId", "item-1")
                    .put("attachmentName", fileName).put("contentKind", "attachment").put("documentName", fileName)
                    .put("breadcrumb", fileName).put("text", text).put("pageNumber", 1).put("pageCount", 1).put("partIndex", 0);
            payload.putArray("folderAncestors").add(folder);
            var pointId = DocumentPage.Part.fromPayload(DocumentPage.DocumentSource.SHAREPOINT, payload).pointId().toString();
            var point = JSON.createObjectNode().put("id", pointId);
            point.putObject("vector").putArray("dense").add(0.1).add(0.2).add(0.3).add(0.4);
            point.set("payload", payload);
            var upsert = JSON.createObjectNode();
            upsert.putArray("points").add(point);
            var request = HttpRequest.newBuilder(URI.create("%s/collections/%s/points".formatted(qdrant.baseUrl(), SHAREPOINT_COLLECTION)))
                    .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(upsert.toString())).build();
            assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }

        private Path copyOfStoredData() throws Exception {
            var source = dataDirectory();
            var target = directory.resolve("data");
            try (var entries = Files.walk(source)) {
                for (var entry : entries.toList()) {
                    var copy = target.resolve(source.relativize(entry).toString());
                    if (Files.isDirectory(entry)) {
                        Files.createDirectories(copy);
                    } else {
                        Files.copy(entry, copy);
                    }
                }
            }
            return target;
        }
    }

    @Test
    void write_shouldStoreTheResultItsTextDifferencesAndTheVerdict() throws IOException {
        var result = result(Map.of("R1", List.of(document(V2, 4, 0.81, "a"))));
        var verdict = new Verdict(List.of("query R1 does not find x in its top 5"), RetrievalCheck.compare(result, result));

        RetrievalCheck.write(directory.resolve("out"), result, verdict);

        assertThat(JSON.readTree(directory.resolve("out/retrieval_java.json").toFile())).isEqualTo(result);
        assertThat(JSON.readTree(directory.resolve("out/retrieval_java.text_differences.json").toFile())).isEmpty();
        assertThat(JSON.readTree(directory.resolve("out/retrieval_java.verdict.json").toFile())).isEqualTo(JSON.readTree("""
                {"passed": false, "problems": ["query R1 does not find x in its top 5"], "lostTop1": [], "top5KeptShare": 1.0}"""));
    }

    @Nested
    @ExtendWith(MockitoExtension.class)
    class OneRunTests {
        private final List<List<String>> commands = new ArrayList<>();
        @Mock
        private VectorSearch vectorSearch;

        @Test
        void oneRun_shouldCheckTheImagesStartTheStackSyncTheDriveThenEverySpaceQueryAndRemoveTheStack() {
            when(vectorSearch.search(any())).thenReturn(List.of());

            var result = RetrievalCheck.oneRun(stack(0), List.of("RENAMEDOC", "HARNESSDOC"), runner(), List.of(query("R1", List.of())));

            assertThat(result).isEqualTo(JSON.createObjectNode().set("R1", JSON.createArrayNode()));
            assertThat(commands).extracting(command -> String.join(" ", command.subList(command.indexOf("job") + 1, command.size())))
                    .containsExactly("docker image inspect java-embedding:1", "docker image inspect java-rag-sync:1",
                            "down -v --remove-orphans", "up -d --wait --wait-timeout 1800 qdrant embedding",
                            "run --rm job sharepoint --drive-id %s".formatted(RetrievalCorpus.DRIVE_ID),
                            "run --rm job confluence --space-key RENAMEDOC", "run --rm job confluence --space-key HARNESSDOC",
                            "down -v --remove-orphans");
        }

        @Test
        void oneRun_shouldRemoveTheStack_whenASyncFails() {
            assertThatThrownBy(() -> RetrievalCheck.oneRun(stack(5), List.of("HARNESSDOC"), runner(), List.of(query("R1", List.of()))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("The sync `sharepoint --drive-id");
            assertThat(String.join(" ", commands.getLast())).endsWith("down -v --remove-orphans");
        }

        // The job's exit code is the given one; every other command succeeds.
        private RetrievalCheckStack stack(int jobExitCode) {
            var variables = new Variables("java-embedding:1", "java-rag-sync:1", "sharepoint_documents", "confluence_documents", 1, 2);
            return new RetrievalCheckStack(directory, variables, directory.resolve("run.log"), (command, _, _, _) -> {
                commands.add(command);
                return command.contains("run") ? jobExitCode : 0;
            }, _ -> true);
        }

        private RetrievalCheckRunner runner() {
            var config = withEnvironment(Map.of("CONFLUENCE_RETRIEVAL_ENABLED", "true", "SHAREPOINT_RETRIEVAL_ENABLED", "true"));
            return new RetrievalCheckRunner(vectorSearch, config, new BudgetManager(config));
        }
    }

    private static Path dataDirectory() throws URISyntaxException {
        return Path.of(RetrievalCheckTest.class.getResource("/retrieval_check").toURI());
    }

    private static Query query(String id, List<Map<String, String>> expected) {
        return new Query(id, "query %s".formatted(id), UNSCOPED, expected);
    }

    private static JsonNode result(Map<String, List<JsonNode>> documentsByQuery) {
        var result = JSON.createObjectNode();
        documentsByQuery.forEach((query, documents) -> result.set(query, JSON.valueToTree(documents)));
        return result;
    }

    private static JsonNode document(Map<String, String> key, int pageNumber, double score, String text) {
        var document = JSON.createObjectNode();
        document.set("document", JSON.valueToTree(key));
        var page = document.putArray("pages").addObject();
        page.put("page_number", pageNumber).put("part_index", 0).put("score", score).put("text", text);
        return document;
    }
}
