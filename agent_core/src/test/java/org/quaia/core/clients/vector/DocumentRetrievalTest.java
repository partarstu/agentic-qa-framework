// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.DocumentRetrievalSettings;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.DocumentRetrieval.DocumentRetrievalException;
import org.quaia.core.clients.vector.DocumentRetrieval.RetrievalScope;
import org.quaia.core.clients.vector.VectorFilter.Condition;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchAny;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;
import org.quaia.core.manager.BudgetManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

@ExtendWith(MockitoExtension.class)
class DocumentRetrievalTest {
    private static final String CONFLUENCE_COLLECTION = "confluence_documents";
    private static final String SHAREPOINT_COLLECTION = "sharepoint_documents";
    private static final String PART_ZERO_OF_ATT_1_PAGE_1 = "5d417914-f4cd-59ab-9252-13cc306b3751";

    @Mock
    private VectorSearch vectorSearch;
    @Mock
    private AgentConfig config;
    private final DocumentRetrievalSettings documentRetrievalSettings = mock(DocumentRetrievalSettings.class);
    private final QdrantSettings qdrantSettings = mock(QdrantSettings.class);
    private final BudgetManager budgetManager = new BudgetManager(new AgentConfig());

    @BeforeEach
    void setUp() {
        lenient().when(config.documentRetrieval()).thenReturn(documentRetrievalSettings);
        lenient().when(config.qdrant()).thenReturn(qdrantSettings);
        lenient().when(documentRetrievalSettings.confluenceEnabled()).thenReturn(true);
        lenient().when(documentRetrievalSettings.sharepointEnabled()).thenReturn(false);
        lenient().when(qdrantSettings.confluenceCollectionName()).thenReturn(CONFLUENCE_COLLECTION);
        lenient().when(qdrantSettings.sharepointCollectionName()).thenReturn(SHAREPOINT_COLLECTION);
        lenient().when(documentRetrievalSettings.maxResults()).thenReturn(5);
        lenient().when(documentRetrievalSettings.minSimilarityScore()).thenReturn(0.64);
        lenient().when(documentRetrievalSettings.maxRetrievedPagesPerDocument()).thenReturn(5);
    }

    @AfterEach
    void clearLogContext() {
        MDC.clear();
    }

    @Test
    void retrieve_shouldReturnNoPages_whenNothingIsSimilarEnough() {
        when(vectorSearch.search(any())).thenReturn(List.of());

        assertThat(retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED)).isEmpty();

        verify(vectorSearch).search(any());
        verify(vectorSearch, never()).retrievePayloads(any(), anyList());
    }

    @Test
    void retrieve_shouldSearchEveryQueryTextInOneSearch_withTheRelevanceGateTheHitFieldsAndRoomForFullDocuments() {
        when(documentRetrievalSettings.maxResults()).thenReturn(3);
        when(documentRetrievalSettings.maxRetrievedPagesPerDocument()).thenReturn(4);

        var query = searchedQuery(List.of("refund limit", "PAY-REF-4"), RetrievalScope.UNSCOPED);

        assertThat(query.collection()).isEqualTo(CONFLUENCE_COLLECTION);
        assertThat(query.texts()).containsExactly("refund limit", "PAY-REF-4");
        assertThat(query.scoreThreshold()).isEqualTo(0.64);
        assertThat(query.limit()).isEqualTo(12);
        assertThat(query.asDocuments()).isFalse();
        assertThat(query.payloadFields()).isEqualTo(DocumentRetrieval.HIT_PAYLOAD_FIELDS).doesNotContain("image");
    }

    @Test
    void retrieve_shouldPinTheSourceAndTurnTheScopeIntoExactConditions() {
        var query = searchedQuery(List.of("query"), new RetrievalScope("DOC", "111", null, null, null));

        assertThat(conditionsOf(query)).containsExactly(condition("source", "confluence"), condition("spaceKey", "DOC"),
                condition("pageId", "111"));
        assertThat(query.filter().mustNot()).isEmpty();
    }

    @Test
    void retrieve_shouldPinTheSource_whenThereIsNoScope() {
        assertThat(conditionsOf(searchedQuery(List.of("query"), RetrievalScope.UNSCOPED))).containsExactly(condition("source", "confluence"));
    }

    @Test
    void retrieve_shouldReturnNothingWithoutAQuery_whenTheSourceHasNoStoredDocumentToMatchTheNameIn() {
        when(vectorSearch.scrollPayloads(any(), any(), anyList())).thenReturn(List.of());

        var messages = loggedMessagesOf(DocumentRetrieval.class,
                () -> assertThat(retrieval().retrieve(List.of("query"), scopeWithName("spec"))).isEmpty());

        verify(vectorSearch, never()).search(any());
        assertThat(messages)
                .contains("No confluence document name contains the referenced name; returning an empty result without a query.");
    }

    @Test
    void retrieve_shouldReturnNothingWithoutAQuery_whenNoDocumentNameContainsTheReferencedName() {
        when(vectorSearch.scrollPayloads(any(), any(), anyList())).thenReturn(List.of(payload("documentName", "spec.pdf")));

        var messages = loggedMessagesOf(DocumentRetrieval.class,
                () -> assertThat(retrieval().retrieve(List.of("query"), scopeWithName("nomatch"))).isEmpty());

        verify(vectorSearch, never()).search(any());
        assertThat(messages)
                .contains("No confluence document name contains the referenced name; returning an empty result without a query.");
    }

    @Test
    void retrieve_shouldScrollTheNamesUnderTheScope_thenQueryTheMatchingNamesExactly() {
        when(vectorSearch.scrollPayloads(any(), any(), anyList())).thenReturn(List.of(payload("documentName", "spec.pdf"),
                payload("documentName", "other.pdf"), payload("documentName", "Spec-v2.pdf"), payload("documentName", "spec.pdf"),
                payload("documentName", ""), payload("pageId", "9")));
        when(vectorSearch.search(any())).thenReturn(List.of(hit(attachment())));
        lenient().when(vectorSearch.retrievePayloads(any(), anyList())).thenReturn(Map.of());
        var scope = new RetrievalScope("DOC", null, "spec", null, null);

        var messages = loggedMessagesOf(DocumentRetrieval.class, () -> assertThat(retrieval().retrieve(List.of("query"), scope)).hasSize(1));

        verify(vectorSearch).scrollPayloads(CONFLUENCE_COLLECTION,
                new VectorFilter(List.of(condition("source", "confluence"), condition("spaceKey", "DOC")), List.of()),
                List.of("documentName"));
        var query = ArgumentCaptor.forClass(VectorQuery.class);
        verify(vectorSearch).search(query.capture());
        assertThat(conditionsOf(query.getValue())).containsExactly(condition("source", "confluence"), condition("spaceKey", "DOC"),
                new FieldCondition("documentName", new MatchAny(List.of("Spec-v2.pdf", "spec.pdf"))));
        assertThat(messages).contains("The referenced document name matched 2 of 4 confluence name(s).");
    }

    @Test
    void retrieve_shouldMatchTheReferencedNameLiterally_ignoringCase() {
        when(vectorSearch.scrollPayloads(any(), any(), anyList())).thenReturn(List.of(payload("documentName", "Payments Spec (v2).pdf"),
                payload("documentName", "Payments Spec v2.pdf"), payload("documentName", "a.b.pdf"), payload("documentName", "axb.pdf")));
        when(vectorSearch.search(any())).thenReturn(List.of());

        retrieval().retrieve(List.of("query"), scopeWithName("SPEC (V2)"));
        retrieval().retrieve(List.of("query"), scopeWithName("a.b"));

        var queries = ArgumentCaptor.forClass(VectorQuery.class);
        verify(vectorSearch, times(2)).search(queries.capture());
        assertThat(queries.getAllValues()).extracting(query -> conditionsOf(query).getLast()).containsExactly(
                new FieldCondition("documentName", new MatchAny(List.of("Payments Spec (v2).pdf"))),
                new FieldCondition("documentName", new MatchAny(List.of("a.b.pdf"))));
    }

    @Test
    void retrieve_shouldFailTheSource_whenTheNamesCannotBeRead() {
        var failure = mock(HttpCallException.class);
        when(vectorSearch.scrollPayloads(any(), any(), anyList())).thenThrow(failure);

        assertThatThrownBy(() -> retrieval().retrieve(List.of("query"), scopeWithName("spec")))
                .isInstanceOf(DocumentRetrievalException.class)
                .hasMessage("Document retrieval failed for: Confluence.")
                .hasCause(failure);
    }

    @Test
    void retrieve_shouldKeepTheBestRankedPartOfEveryAttachmentPage_andEveryPassage_andReadTheImagesInOneCall() {
        when(vectorSearch.search(any())).thenReturn(List.of(
                hit(attachment().put("partIndex", 2).put("text", "page 1 part 2")),
                hit(attachment().put("partIndex", 3).put("text", "page 1 part 3")),
                hit(attachment().put("pageNumber", 2).put("partIndex", 2).put("text", "page 2")),
                hit(pageBody()),
                hit(pageBody().put("partIndex", 1).put("text", "design body chunk 2"))));
        when(vectorSearch.retrievePayloads(any(), anyList())).thenReturn(Map.of());

        var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

        assertThat(pages).extracting(page -> page.part().text())
                .containsExactly("page 1 part 2", "page 2", "design body text", "design body chunk 2");
        verify(vectorSearch).retrievePayloads(eq(CONFLUENCE_COLLECTION), argThat(ids -> ids.size() == 2));
    }

    @Test
    void retrieve_shouldKeepThePassagesApartByDocumentName_whenTheyHaveNoPageId() {
        when(vectorSearch.search(any())).thenReturn(List.of(
                hit(pageBody().put("pageId", "").put("documentName", "A").put("text", "a1")),
                hit(pageBody().put("pageId", "").put("documentName", "B").put("text", "b1")),
                hit(pageBody().put("pageId", "").put("documentName", "A").put("partIndex", 1).put("text", "a2"))));

        var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

        assertThat(pages).extracting(page -> page.part().text()).containsExactly("a1", "b1", "a2");
    }

    @Test
    void retrieve_shouldKeepAtMostThePageCapOfPassagesPerPage_theBestRankedOnes() {
        when(documentRetrievalSettings.maxRetrievedPagesPerDocument()).thenReturn(3);
        var hits = IntStream.of(4, 0, 2, 5, 1).mapToObj(index -> hit(pageBody().put("partIndex", index).put("text", "passage %d"
                .formatted(index)))).toList();
        when(vectorSearch.search(any())).thenReturn(hits);

        var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

        assertThat(pages).extracting(page -> page.part().text()).containsExactly("passage 4", "passage 0", "passage 2");
    }

    @Test
    void retrieve_shouldTakeThePageImageFromThePartZeroPointOfThePage() {
        when(vectorSearch.search(any())).thenReturn(List.of(hit(attachment())));
        when(vectorSearch.retrievePayloads(CONFLUENCE_COLLECTION, List.of(PART_ZERO_OF_ATT_1_PAGE_1)))
                .thenReturn(Map.of(PART_ZERO_OF_ATT_1_PAGE_1, payload("image", "cG5n\nLWJ5dGVz")));

        var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

        assertThat(pages).singleElement().satisfies(page -> assertThat(page.image()).isEqualTo("cG5nLWJ5dGVz"));
    }

    @Test
    void retrieve_shouldLeaveThePagesOnTheirText_whenTheImagesCannotBeRead() {
        when(vectorSearch.search(any())).thenReturn(List.of(hit(attachment())));
        when(vectorSearch.retrievePayloads(any(), anyList())).thenThrow(new UncheckedIOException(new IOException("qdrant down")));

        var messages = loggedMessagesOf(DocumentRetrieval.class,
                () -> assertThat(retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED)).singleElement()
                        .satisfies(page -> assertThat(page.image()).isNull()));

        assertThat(messages).contains("Failed to fetch 1 page image(s); the pages fall back to their text.");
    }

    @Test
    void retrieve_shouldLeaveAPageOnItsText_whenItsStoredImageIsNoValidBase64() {
        when(vectorSearch.search(any())).thenReturn(List.of(hit(attachment())));
        when(vectorSearch.retrievePayloads(any(), anyList())).thenReturn(Map.of(PART_ZERO_OF_ATT_1_PAGE_1, payload("image", "c")));

        assertThat(retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED)).singleElement()
                .satisfies(page -> assertThat(page.image()).isNull());
    }

    @Test
    void retrieve_shouldKeepAtMostThePageCapPerDocument_andCountADocumentOnceTowardTheDocumentLimit() {
        when(documentRetrievalSettings.maxRetrievedPagesPerDocument()).thenReturn(3);
        var hits = new ArrayList<ScoredPoint>();
        IntStream.rangeClosed(1, 8)
                .forEach(number -> hits.add(hit(attachment().put("pageNumber", number).put("text", "big %d".formatted(number)))));
        IntStream.rangeClosed(2, 7).forEach(number -> hits.add(hit(attachment().put("attachmentId", "att-%d".formatted(number))
                .put("documentName", "doc%d.pdf".formatted(number)).put("text", "doc%d".formatted(number)))));
        when(vectorSearch.search(any())).thenReturn(hits);
        when(vectorSearch.retrievePayloads(any(), anyList())).thenReturn(Map.of());

        var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

        assertThat(pages).extracting(page -> page.part().text()).containsExactly("big 1", "big 2", "big 3", "doc2", "doc3", "doc4", "doc5");
    }

    @Test
    void retrieve_shouldReturnNoPages_andQueryNothing_whenNoSourceHasRetrievalEnabled() {
        when(documentRetrievalSettings.confluenceEnabled()).thenReturn(false);

        var messages = loggedMessagesOf(DocumentRetrieval.class,
                () -> assertThat(retrieval().retrieve(List.of("query"), scopeWithName("spec"))).isEmpty());

        verify(vectorSearch, never()).search(any());
        assertThat(messages).containsExactly("No document source has retrieval enabled; returning no reference documentation.");
    }

    @Test
    void retrieve_shouldRunTheSourceQueriesWithTheLogFieldsOfTheTask() {
        MDC.put("taskId", "task-7");
        var taskIdsSeen = new ArrayList<String>();
        when(vectorSearch.search(any())).thenAnswer(_ -> {
            taskIdsSeen.add(MDC.get("taskId"));
            return List.of();
        });

        retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

        assertThat(taskIdsSeen).containsExactly("task-7");
    }

    @Nested
    class BothSources {

        @BeforeEach
        void enableSharepoint() {
            when(documentRetrievalSettings.sharepointEnabled()).thenReturn(true);
        }

        @Test
        void retrieve_shouldApplyEverySourceItsOwnScopeFieldsOnly() {
            when(vectorSearch.search(any())).thenReturn(List.of());

            retrieval().retrieve(List.of("query"), new RetrievalScope("DOC", null, null, "drive1", "/Specs/"));

            var queries = ArgumentCaptor.forClass(VectorQuery.class);
            verify(vectorSearch, times(2)).search(queries.capture());
            var byCollection = queries.getAllValues().stream().collect(toMap(VectorQuery::collection, identity()));
            assertThat(conditionsOf(byCollection.get(CONFLUENCE_COLLECTION)))
                    .containsExactly(condition("source", "confluence"), condition("spaceKey", "DOC"));
            assertThat(conditionsOf(byCollection.get(SHAREPOINT_COLLECTION))).containsExactly(condition("source", "sharepoint"),
                    condition("driveId", "drive1"), condition("folderAncestors", "Specs"));
        }

        @Test
        void retrieve_shouldMergeTheSourcesByRank_notByScore() {
            stubHits(CONFLUENCE_COLLECTION, hit(pageBody().put("text", "c1"), 0.9),
                    hit(pageBody().put("pageId", "223").put("text", "c2"), 0.8));
            stubHits(SHAREPOINT_COLLECTION, hit(sharepointBody("s1"), 0.95));

            var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

            assertThat(pages).extracting(page -> page.part().text()).containsExactly("c1", "s1", "c2");
        }

        @Test
        void retrieve_shouldCutTheMergedDocumentsToTheDocumentLimitAcrossTheSources() {
            when(documentRetrievalSettings.maxResults()).thenReturn(4);
            stubHits(CONFLUENCE_COLLECTION, IntStream.range(0, 3)
                    .mapToObj(n -> hit(pageBody().put("pageId", String.valueOf(n)).put("text", "c%d".formatted(n))))
                    .toArray(ScoredPoint[]::new));
            stubHits(SHAREPOINT_COLLECTION, IntStream.range(0, 3)
                    .mapToObj(n -> hit(sharepointBody("s%d".formatted(n)).put("pageId", String.valueOf(n))))
                    .toArray(ScoredPoint[]::new));

            var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

            assertThat(pages).extracting(page -> page.part().text()).containsExactly("c0", "s0", "c1", "s1");
        }

        @Test
        void retrieve_shouldReadThePageImagesOfEverySourceFromItsOwnCollection() {
            stubHits(CONFLUENCE_COLLECTION, hit(attachment()));
            stubHits(SHAREPOINT_COLLECTION,
                    hit(attachment().put("source", "sharepoint").put("attachmentId", "01ABC").put("pageNumber", 4)));
            when(vectorSearch.retrievePayloads(CONFLUENCE_COLLECTION, List.of(PART_ZERO_OF_ATT_1_PAGE_1)))
                    .thenReturn(Map.of(PART_ZERO_OF_ATT_1_PAGE_1, payload("image", "Y29uZg==")));
            when(vectorSearch.retrievePayloads(SHAREPOINT_COLLECTION, List.of("4545293f-399f-5373-9a22-6d2d2ce2ee9e")))
                    .thenReturn(Map.of("4545293f-399f-5373-9a22-6d2d2ce2ee9e", payload("image", "c2hhcmU=")));

            var pages = retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED);

            assertThat(pages).extracting(DocumentPage::image).containsExactly("Y29uZg==", "c2hhcmU=");
        }

        @Test
        void retrieve_shouldFailWhole_namingTheSourceThatFailed() {
            stubHits(CONFLUENCE_COLLECTION, hit(pageBody()));
            var failure = new IllegalStateException("collection gone");
            when(vectorSearch.search(argThat(query -> query != null && query.collection().equals(SHAREPOINT_COLLECTION)))).thenThrow(failure);

            var messages = loggedMessagesOf(DocumentRetrieval.class,
                    () -> assertThatThrownBy(() -> retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED))
                            .isInstanceOf(DocumentRetrievalException.class)
                            .hasMessage("Document retrieval failed for: SharePoint.")
                            .hasCause(failure));

            assertThat(messages).containsExactly("sharepoint document retrieval failed.");
        }

        @Test
        void retrieve_shouldNameEveryFailedSource_whenAllFail() {
            var confluenceFailure = new IllegalStateException("down");
            var sharepointFailure = new UncheckedIOException(new IOException("down"));
            when(vectorSearch.search(any())).thenAnswer(invocation -> {
                throw invocation.<VectorQuery>getArgument(0).collection().equals(CONFLUENCE_COLLECTION) ? confluenceFailure : sharepointFailure;
            });

            assertThatThrownBy(() -> retrieval().retrieve(List.of("query"), RetrievalScope.UNSCOPED))
                    .isInstanceOf(DocumentRetrievalException.class)
                    .hasMessage("Document retrieval failed for: Confluence, SharePoint.")
                    .hasCause(confluenceFailure)
                    .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(sharepointFailure));
        }

        private void stubHits(String collection, ScoredPoint... hits) {
            when(vectorSearch.search(argThat(query -> query != null && query.collection().equals(collection)))).thenReturn(List.of(hits));
        }
    }

    @Nested
    class Assembly {

        @Test
        void assemble_shouldGiveTheImageOfAnAttachmentPageAfterItsHeader_insteadOfItsText() {
            var documentation = DocumentRetrieval.assemble(List.of(new DocumentPage(part(attachment()), "cG5n")));

            var contents = documentation.contents();
            assertThat(contents).hasSize(2);
            assertThat(contents.getFirst()).isInstanceOfSatisfying(TextContent.class,
                    text -> assertThat(text.text()).isEqualTo("Reference documentation: " + documentation.labels().getFirst()));
            assertThat(contents.getLast()).isInstanceOfSatisfying(ImageContent.class, image -> {
                assertThat(image.image().base64Data()).isEqualTo("cG5n");
                assertThat(image.image().mimeType()).isEqualTo("image/png");
            });
        }

        @Test
        void assemble_shouldGiveTheTextOfAPageWithoutImage() {
            var contents = DocumentRetrieval.assemble(List.of(new DocumentPage(part(attachment()), null))).contents();

            assertThat(contents.getLast()).isEqualTo(TextContent.from("breadcrumb plus content"));
        }

        @Test
        void assemble_shouldLeaveOutAPageWithNeitherImageNorText_withItsHeaderAndLabel() {
            var documentation = DocumentRetrieval.assemble(List.of(new DocumentPage(part(attachment().put("text", "")), null),
                    new DocumentPage(part(pageBody()), null)));

            assertThat(documentation.contents()).hasSize(2);
            assertThat(documentation.labels()).containsExactly(DocumentRetrieval.label(part(pageBody())));
        }

        @Test
        void header_shouldIdentifyASharepointFileByNamePageAndFolder() {
            var sharepointFile = attachment().put("source", "sharepoint").put("attachmentName", "FEH_Payments_Spec_v2.pdf")
                    .put("pageNumber", 4).put("pageCount", 6).put("folderPath", "Specs").put("pageUrl", "https://ignored");

            assertThat(headerOf(sharepointFile))
                    .isEqualTo("Reference documentation: FEH_Payments_Spec_v2.pdf, page 4 of 6 (source: SharePoint; folder: Specs)");
        }

        @Test
        void header_shouldNameTheDriveRoot_whenASharepointFileHasNoFolder() {
            assertThat(headerOf(attachment().put("source", "sharepoint").put("folderPath", "").put("pageCount", 0)))
                    .isEqualTo("Reference documentation: spec.pdf, page 1 (source: SharePoint; folder: (drive root))");
        }

        @Test
        void header_shouldNameTheSpaceAndTheHostPage_ofAConfluenceAttachment() {
            assertThat(headerOf(attachment())).isEqualTo(
                    "Reference documentation: spec.pdf, page 1 of 2 (source: Confluence; space: DOC; Confluence page: Spec page)");
        }

        @Test
        void header_shouldIdentifyAPassageByTitleSectionHeadingsAndOneBasedPassageNumber_withItsUrl() {
            assertThat(headerOf(pageBody().put("partIndex", 2).put("breadcrumb", "Design page > Login > Lockout"))).isEqualTo(
                    "Reference documentation: Design page > Login > Lockout, passage 3 (source: Confluence; space: DOC; "
                            + "URL: https://confluence/pages/222)");
        }

        @Test
        void header_shouldIdentifyAPassageByItsTitle_whenItHasNoBreadcrumb() {
            assertThat(headerOf(pageBody().put("breadcrumb", "").putNull("pageUrl")))
                    .isEqualTo("Reference documentation: Design page, passage 1 (source: Confluence; space: DOC)");
        }

        @Test
        void header_shouldLeaveOutTheUrl_whenAPassageHasNone() {
            assertThat(headerOf(pageBody().putNull("pageUrl")))
                    .isEqualTo("Reference documentation: Design page, passage 1 (source: Confluence; space: DOC)");
        }

        private static String headerOf(ObjectNode payload) {
            return ((TextContent) DocumentRetrieval.assemble(List.of(new DocumentPage(part(payload), null))).contents().getFirst())
                    .text();
        }
    }

    @Test
    void hitPayloadFields_shouldHoldEveryFieldOfAPartButTheWriteOnlyOnes_andNeverThePageImage() {
        var writeOnlyFields = List.of("driveId", "folderAncestors", "mediaType", "image");
        var fieldsRead = Arrays.stream(Part.class.getRecordComponents())
                .map(RecordComponent::getName)
                .filter(name -> !writeOnlyFields.contains(name))
                .toList();

        assertThat(DocumentRetrieval.HIT_PAYLOAD_FIELDS).containsExactlyInAnyOrderElementsOf(fieldsRead).doesNotContain("image");
    }

    @Test
    void retrievalScope_shouldTreatEmptyFieldsAsAbsent_andTrimTheSlashesOfTheFolder() {
        assertThat(new RetrievalScope("", "", "", "", "/")).isEqualTo(RetrievalScope.UNSCOPED);
        assertThat(new RetrievalScope(null, null, null, null, "/Specs/Archive/").folderPath()).isEqualTo("Specs/Archive");
    }

    @Test
    void interleave_shouldTakeTheFirstOfEveryList_thenTheSecond() {
        assertThat(DocumentRetrieval.interleave(List.of(List.of("a1", "a2", "a3"), List.of(), List.of("b1"))))
                .containsExactly("a1", "b1", "a2", "a3");
    }

    private DocumentRetrieval retrieval() {
        return new DocumentRetrieval(vectorSearch, config, budgetManager);
    }

    private VectorQuery searchedQuery(List<String> texts, RetrievalScope scope) {
        when(vectorSearch.search(any())).thenReturn(List.of());
        retrieval().retrieve(texts, scope);
        var query = ArgumentCaptor.forClass(VectorQuery.class);
        verify(vectorSearch).search(query.capture());
        return query.getValue();
    }

    private static List<Condition> conditionsOf(VectorQuery query) {
        assertThat(query.filter()).isNotNull();
        return List.copyOf(query.filter().must());
    }

    private static FieldCondition condition(String field, String value) {
        return new FieldCondition(field, new MatchValue(value));
    }

    private static RetrievalScope scopeWithName(String documentName) {
        return new RetrievalScope(null, null, documentName, null, null);
    }

    private static ScoredPoint hit(JsonNode payload) {
        return hit(payload, 0.9);
    }

    private static ScoredPoint hit(JsonNode payload, double score) {
        return new ScoredPoint("point-%s".formatted(payload.hashCode()), score, payload);
    }

    private static Part part(JsonNode payload) {
        return Part.fromPayload(DocumentSource.valueOf(payload.path("source").asText().toUpperCase(Locale.ROOT)), payload);
    }

    private static ObjectNode payload(String field, String value) {
        return JsonNodeFactory.instance.objectNode().put(field, value);
    }

    private static ObjectNode attachment() {
        return JsonNodeFactory.instance.objectNode()
                .put("source", "confluence").put("spaceKey", "DOC").put("pageId", "111").put("pageTitle", "Spec page")
                .put("pageUrl", "https://confluence/pages/111").put("attachmentId", "att-1").put("attachmentName", "spec.pdf")
                .put("contentKind", "attachment").put("documentName", "spec.pdf").put("breadcrumb", "Spec page > spec.pdf > page 1")
                .put("text", "breadcrumb plus content").put("pageNumber", 1).put("pageCount", 2).put("partIndex", 1);
    }

    private static ObjectNode pageBody() {
        return JsonNodeFactory.instance.objectNode()
                .put("source", "confluence").put("spaceKey", "DOC").put("pageId", "222").put("pageTitle", "Design page")
                .put("pageUrl", "https://confluence/pages/222").putNull("attachmentId").putNull("attachmentName")
                .put("contentKind", "page_body").put("documentName", "Design page").put("breadcrumb", "Design page")
                .put("text", "design body text").putNull("pageNumber").putNull("pageCount").put("partIndex", 0);
    }

    private static ObjectNode sharepointBody(String text) {
        return pageBody().put("source", "sharepoint").put("spaceKey", "").put("pageId", "").put("text", text);
    }
}
