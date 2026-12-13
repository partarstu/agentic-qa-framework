// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.RetrievalCheckRunner.Query;
import org.quaia.core.clients.vector.RetrievalCheckRunner.QuerySet;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.HasId;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;
import org.quaia.core.manager.BudgetManager;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.quaia.core.TestAgentConfigs.withEnvironment;

@ExtendWith(MockitoExtension.class)
class RetrievalCheckRunnerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONFLUENCE_COLLECTION = "confluence_documents_check";
    private static final String SHAREPOINT_COLLECTION = "sharepoint_documents_check";
    private static final String QUERY_SET = """
            {"description": "two queries", "drive_id": "drive-1", "not_applicable": [{"id": "R7", "reason": "no corpus document"}],
             "queries": [
               {"id": "R1", "use_case": "unscoped", "text": "refund limit", "scope": {}, "expected": [{"source": "sharepoint",
                "path": "Specs/v2.pdf"}], "grounding": "spec v2"},
               {"id": "R3", "text": "refund window", "scope": {"folder_path": "Specs", "space_key": "HARNESSDOC"}, "expected": []}
             ]}""";

    @Mock
    private VectorSearch vectorSearch;
    private final AgentConfig config = withEnvironment(Map.of("CONFLUENCE_RETRIEVAL_ENABLED", "true",
            "SHAREPOINT_RETRIEVAL_ENABLED", "true", "QDRANT_CONFLUENCE_COLLECTION_NAME", CONFLUENCE_COLLECTION,
            "QDRANT_SHAREPOINT_COLLECTION_NAME", SHAREPOINT_COLLECTION));
    private final Map<String, Double> scoresById = new HashMap<>();
    private final Map<String, List<ObjectNode>> hitsByCollection = new HashMap<>();

    // Lenient, since the tests of the query set run no query.
    @BeforeEach
    void answerSearches() {
        lenient().when(vectorSearch.search(any())).thenAnswer(invocation -> answer(invocation.getArgument(0)));
    }

    @Test
    void run_shouldReturnEveryQuerysDocumentsRankedByTheirFirstPage_withEachPagesNumberPartScoreAndText() throws Exception {
        hitsByCollection.put(SHAREPOINT_COLLECTION, List.of(sharepointPage("Specs", "v2.pdf", 4, "refund limit 2,500 EUR", 0.81),
                sharepointPage("", "FEH_Glossary.md", 1, "glossary", 0.72), sharepointPage("Specs", "v2.pdf", 2, "currencies", 0.7)));
        hitsByCollection.put(CONFLUENCE_COLLECTION, List.of(confluencePageBody("Password Reset Requirements", "valid for 60 minutes", 0.77),
                confluenceAttachment("limits.xls", 1, "limits", 0.66)));

        var result = runQuerySet();

        var expectedR1 = """
                [{"document": {"source": "confluence", "space_key": "HARNESSDOC", "title": "Password Reset Requirements"},
                  "pages": [{"page_number": null, "part_index": 0, "score": 0.77, "text": "valid for 60 minutes"}]},
                 {"document": {"source": "sharepoint", "path": "Specs/v2.pdf"},
                  "pages": [{"page_number": 4, "part_index": 0, "score": 0.81, "text": "refund limit 2,500 EUR"},
                            {"page_number": 2, "part_index": 0, "score": 0.7, "text": "currencies"}]},
                 {"document": {"source": "confluence", "space_key": "HARNESSDOC", "title": "limits.xls"},
                  "pages": [{"page_number": 1, "part_index": 0, "score": 0.66, "text": "limits"}]},
                 {"document": {"source": "sharepoint", "path": "FEH_Glossary.md"},
                  "pages": [{"page_number": 1, "part_index": 0, "score": 0.72, "text": "glossary"}]}]""";
        assertThat(result.fieldNames()).toIterable().containsExactly("R1", "R3");
        assertThat(result.get("R1")).isEqualTo(JSON.readTree(expectedR1));
    }

    @Test
    void run_shouldScoreTheReturnedPartsOfEachSourceByTheirIdsInTheirCollection_withTheQueryTextAndNoThreshold() throws Exception {
        var specPage = sharepointPage("Specs", "v2.pdf", 4, "refund limit", 0.81);
        var glossary = sharepointPage("", "FEH_Glossary.md", 1, "glossary", 0.72);
        hitsByCollection.put(SHAREPOINT_COLLECTION, List.of(specPage, glossary));

        runQuerySet();

        var scoreQueries = searches().stream().filter(RetrievalCheckRunnerTest::isScoreQuery).toList();
        assertThat(scoreQueries).hasSize(2).allSatisfy(query -> {
            assertThat(query.collection()).isEqualTo(SHAREPOINT_COLLECTION);
            assertThat(query.texts()).hasSize(1);
            assertThat(query.limit()).isEqualTo(2);
            assertThat(query.scoreThreshold()).isNull();
            assertThat(query.asDocuments()).isFalse();
            assertThat(query.payloadFields()).containsExactly("partIndex");
            assertThat(((HasId) query.filter().must().getFirst()).ids()).containsExactly(pointId(specPage), pointId(glossary));
        });
        assertThat(scoreQueries).extracting(query -> query.texts().getFirst()).containsExactly("refund limit", "refund window");
    }

    @Test
    void run_shouldTurnTheQueryScopeIntoTheRetrievalScopeOfEachSource() throws Exception {
        runQuerySet();

        var scopedRetrievals = searches().stream()
                .filter(query -> !isScoreQuery(query) && query.texts().getFirst().equals("refund window"))
                .toList();
        assertThat(scopedRetrievals).extracting(VectorQuery::collection, query -> List.copyOf(query.filter().must()))
                .containsExactlyInAnyOrder(
                        tuple(SHAREPOINT_COLLECTION, List.of(condition("source", "sharepoint"), condition("folderAncestors", "Specs"))),
                        tuple(CONFLUENCE_COLLECTION, List.of(condition("source", "confluence"), condition("spaceKey", "HARNESSDOC"))));
    }

    @Test
    void run_shouldReturnAnEmptyList_forAQueryThatFindsNothing() throws Exception {
        var result = runQuerySet();

        assertThat(result.get("R1")).isEmpty();
        assertThat(searches()).noneMatch(RetrievalCheckRunnerTest::isScoreQuery);
    }

    @Test
    void run_shouldFail_whenTheScoreSearchMissesAReturnedPart() {
        var page = sharepointPage("Specs", "v2.pdf", 4, "refund limit", 0.81);
        hitsByCollection.put(SHAREPOINT_COLLECTION, List.of(page));
        scoresById.remove(pointId(page).toString());

        assertThatThrownBy(this::runQuerySet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The dense search returned no score for point %s of 'v2.pdf'".formatted(pointId(page)));
    }

    @Test
    void querySet_shouldReadEachQuerysIdTextScopeAndExpectedDocuments_andIgnoreTheOtherFields() throws Exception {
        var queries = JSON.readValue(QUERY_SET, QuerySet.class).queries();

        assertThat(queries).extracting(Query::id, Query::text).containsExactly(tuple("R1", "refund limit"), tuple("R3", "refund window"));
        assertThat(queries.getFirst().expected()).containsExactly(Map.of("source", "sharepoint", "path", "Specs/v2.pdf"));
        assertThat(queries.get(1).scope().toRetrievalScope()).isEqualTo(new DocumentRetrieval.RetrievalScope("HARNESSDOC", null, null, null,
                "Specs"));
    }

    @Test
    void querySet_shouldFail_whenAQueryScopeNamesAFieldOfNoRetrievalScope() {
        assertThatThrownBy(() -> JSON.readValue("""
                {"queries": [{"id": "R1", "text": "refund", "scope": {"folder": "Specs"}}]}""", QuerySet.class))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("\"folder\"");
    }

    @Test
    void querySet_shouldFail_whenAQueryHasNoScope() {
        assertThatThrownBy(() -> JSON.readValue("""
                {"queries": [{"id": "R7", "text": "refund"}]}""", QuerySet.class))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("A query needs an id, a text and a scope, but 'R7' lacks one");
    }

    @Test
    void querySet_shouldFail_whenItHasNoQueries() {
        assertThatThrownBy(() -> JSON.readValue("{\"description\": \"none\"}", QuerySet.class))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("The query set has no queries");
    }

    private JsonNode runQuerySet() throws JsonProcessingException {
        var queries = JSON.readValue(QUERY_SET, QuerySet.class).queries();
        return JSON.valueToTree(new RetrievalCheckRunner(vectorSearch, config, new BudgetManager(config)).run(queries));
    }

    private List<ScoredPoint> answer(VectorQuery query) {
        if (isScoreQuery(query)) {
            var pointIds = ((HasId) query.filter().must().getFirst()).ids();
            return pointIds.stream()
                    .filter(pointId -> scoresById.containsKey(pointId.toString()))
                    .map(pointId -> new ScoredPoint(pointId.toString(), scoresById.get(pointId.toString()), null))
                    .toList();
        }
        // Unlike the real search, the double ignores the scope, so every query of the set finds the same pages.
        return hitsByCollection.getOrDefault(query.collection(), List.of()).stream()
                .map(payload -> new ScoredPoint(pointId(payload).toString(), 0.5, payload))
                .toList();
    }

    private List<VectorQuery> searches() {
        var queries = ArgumentCaptor.forClass(VectorQuery.class);
        verify(vectorSearch, atLeastOnce()).search(queries.capture());
        return queries.getAllValues();
    }

    private static boolean isScoreQuery(VectorQuery query) {
        return query.filter() != null && !query.filter().must().isEmpty() && query.filter().must().getFirst() instanceof HasId;
    }

    private ObjectNode sharepointPage(String folder, String fileName, int pageNumber, String text, double score) {
        var path = folder.isEmpty() ? fileName : "%s/%s".formatted(folder, fileName);
        var payload = JsonNodeFactory.instance.objectNode()
                .put("source", "sharepoint").put("spaceKey", "").put("pageId", "").put("pageTitle", fileName)
                .put("folderPath", folder).put("attachmentId", "item-%s".formatted(path)).put("attachmentName", fileName)
                .put("contentKind", "attachment").put("documentName", fileName).put("breadcrumb", path).put("text", text)
                .put("pageNumber", pageNumber).put("pageCount", 6).put("partIndex", 0);
        scoresById.put(pointId(payload).toString(), score);
        return payload;
    }

    private ObjectNode confluencePageBody(String title, String text, double score) {
        var payload = JsonNodeFactory.instance.objectNode()
                .put("source", "confluence").put("spaceKey", "HARNESSDOC").put("pageId", "6606").put("pageTitle", title)
                .putNull("attachmentId").putNull("attachmentName").put("contentKind", "page_body").put("documentName", title)
                .put("breadcrumb", title).put("text", text).putNull("pageNumber").putNull("pageCount").put("partIndex", 0);
        scoresById.put(pointId(payload).toString(), score);
        return payload;
    }

    private ObjectNode confluenceAttachment(String fileName, int pageNumber, String text, double score) {
        var payload = JsonNodeFactory.instance.objectNode()
                .put("source", "confluence").put("spaceKey", "HARNESSDOC").put("pageId", "7707").put("pageTitle", "Rename Candidate")
                .put("attachmentId", "att-%s".formatted(fileName)).put("attachmentName", fileName).put("contentKind", "attachment")
                .put("documentName", fileName).put("breadcrumb", fileName).put("text", text).put("pageNumber", pageNumber)
                .put("pageCount", 1).put("partIndex", 0);
        scoresById.put(pointId(payload).toString(), score);
        return payload;
    }

    private static PointId pointId(ObjectNode payload) {
        var source = DocumentSource.valueOf(payload.path("source").asText().toUpperCase(Locale.ROOT));
        return Part.fromPayload(source, payload).pointId();
    }

    private static FieldCondition condition(String field, String value) {
        return new FieldCondition(field, new MatchValue(value));
    }
}
