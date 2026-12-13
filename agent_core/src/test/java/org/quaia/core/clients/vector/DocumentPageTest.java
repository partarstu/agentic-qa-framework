// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.quaia.core.clients.vector.DocumentPage.ContentKind;
import org.quaia.core.clients.vector.DocumentPage.Part;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.ATTACHMENT;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.PAGE_BODY;
import static org.quaia.core.clients.vector.DocumentPage.DocumentSource.CONFLUENCE;
import static org.quaia.core.clients.vector.DocumentPage.DocumentSource.SHAREPOINT;

class DocumentPageTest {
    // The payloads are written by the plain mapper of HttpCalls, which sends every upsert body.
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Part PAGE_BODY_CHUNK = new Part(CONFLUENCE, "DEV", "111", "Home", null, null, null, "https://wiki/x", null, null,
            null, PAGE_BODY, "Home", "Home > A", "Home > A\n\nbody", null, null, 2, null);
    private static final Part CONFLUENCE_ATTACHMENT_PAGE = new Part(CONFLUENCE, "DEV", "111", "Home", null, null, null, "https://wiki/x",
            "att-9", "guide.pdf", "application/pdf", ATTACHMENT, "guide.pdf", "Home > guide.pdf > page 2 of 3", "t", 2, 3, 0, "cG5n");
    private static final Part SHAREPOINT_FILE_PAGE = new Part(SHAREPOINT, "", "item-1", "spec.docx", "drive-1", "Specs/Archive",
            List.of("Specs", "Specs/Archive"), null, "item-1", "spec.docx", null, ATTACHMENT, "spec.docx",
            "Specs/Archive/spec.docx > page 1 of 1", "x", 1, 1, 1, null);
    private static final Part ATTACHMENT_WITHOUT_PAGE_NUMBER = new Part(CONFLUENCE, "", "5", "", null, null, null, null, "att-1", null,
            null, ATTACHMENT, "a", "b", "c", null, null, 0, null);

    static Stream<Arguments> storedParts() {
        return Stream.of(
                Arguments.of(PAGE_BODY_CHUNK, "eee74360-f5f5-58da-8820-cc4174f7af4b", """
                        {"source": "confluence", "spaceKey": "DEV", "pageId": "111", "pageTitle": "Home", "driveId": null,
                         "folderPath": null, "folderAncestors": null, "pageUrl": "https://wiki/x", "attachmentId": null,
                         "attachmentName": null, "mediaType": null, "contentKind": "page_body", "documentName": "Home",
                         "breadcrumb": "Home > A", "text": "Home > A\\n\\nbody", "pageNumber": null, "pageCount": null, "partIndex": 2,
                         "image": null}"""),
                Arguments.of(CONFLUENCE_ATTACHMENT_PAGE, "06d0afce-b3f1-5132-b33c-ec38290e4798", """
                        {"source": "confluence", "spaceKey": "DEV", "pageId": "111", "pageTitle": "Home", "driveId": null,
                         "folderPath": null, "folderAncestors": null, "pageUrl": "https://wiki/x", "attachmentId": "att-9",
                         "attachmentName": "guide.pdf", "mediaType": "application/pdf", "contentKind": "attachment",
                         "documentName": "guide.pdf", "breadcrumb": "Home > guide.pdf > page 2 of 3", "text": "t", "pageNumber": 2,
                         "pageCount": 3, "partIndex": 0, "image": "cG5n"}"""),
                Arguments.of(SHAREPOINT_FILE_PAGE, "f59d149d-6b24-529f-94bf-489513f7526b", """
                        {"source": "sharepoint", "spaceKey": "", "pageId": "item-1", "pageTitle": "spec.docx", "driveId": "drive-1",
                         "folderPath": "Specs/Archive", "folderAncestors": ["Specs", "Specs/Archive"], "pageUrl": null,
                         "attachmentId": "item-1", "attachmentName": "spec.docx", "mediaType": null, "contentKind": "attachment",
                         "documentName": "spec.docx", "breadcrumb": "Specs/Archive/spec.docx > page 1 of 1", "text": "x",
                         "pageNumber": 1, "pageCount": 1, "partIndex": 1, "image": null}"""),
                Arguments.of(ATTACHMENT_WITHOUT_PAGE_NUMBER, "bba5c112-1939-5ca6-9e36-5215237a2f63", """
                        {"source": "confluence", "spaceKey": "", "pageId": "5", "pageTitle": "", "driveId": null, "folderPath": null,
                         "folderAncestors": null, "pageUrl": null, "attachmentId": "att-1", "attachmentName": null, "mediaType": null,
                         "contentKind": "attachment", "documentName": "a", "breadcrumb": "b", "text": "c", "pageNumber": null,
                         "pageCount": null, "partIndex": 0, "image": null}"""));
    }

    private static List<String> fieldNames(JsonNode node) {
        var names = new ArrayList<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @ParameterizedTest
    @MethodSource("storedParts")
    void serialization_shouldWriteThePayloadOfTheStoredPart_withEveryFieldInItsOrder(Part part, String pointId, String payload)
            throws Exception {
        var expected = MAPPER.readTree(payload);

        var written = MAPPER.readTree(MAPPER.writeValueAsString(part));

        assertThat(written).isEqualTo(expected);
        assertThat(fieldNames(written)).containsExactlyElementsOf(fieldNames(expected));
    }

    @ParameterizedTest
    @MethodSource("storedParts")
    void pointId_shouldBeTheNameBasedUuidOfTheSourceDocumentPageAndPartIndex(Part part, String pointId, String payload) {
        assertThat(part.pointId()).isEqualTo(PointId.of(UUID.fromString(pointId)));
    }

    @ParameterizedTest
    @MethodSource("storedParts")
    void fromPayload_shouldReadBackEveryFieldOfAStoredPart(Part part, String pointId, String payload) throws Exception {
        assertThat(Part.fromPayload(part.source(), MAPPER.readTree(payload))).isEqualTo(part);
    }

    @Test
    void toIndexedRecord_shouldIndexThePartUnderItsPointIdWithItsText() {
        var indexed = CONFLUENCE_ATTACHMENT_PAGE.toIndexedRecord();

        assertThat(indexed.id()).isEqualTo(CONFLUENCE_ATTACHMENT_PAGE.pointId());
        assertThat(indexed.text()).isEqualTo("t");
        assertThat(indexed.payload()).isSameAs(CONFLUENCE_ATTACHMENT_PAGE);
    }

    @Test
    void pageImagePointId_shouldBeThePointIdOfTheFirstPartOfTheSamePage() {
        var laterPart = new Part(CONFLUENCE, "DEV", "111", "Home", null, null, null, "https://wiki/x", "att-9", "guide.pdf",
                "application/pdf", ATTACHMENT, "guide.pdf", "Home > guide.pdf > page 2 of 3", "t2", 2, 3, 4, null);

        assertThat(laterPart.pageImagePointId()).contains("06d0afce-b3f1-5132-b33c-ec38290e4798");
        assertThat(PAGE_BODY_CHUNK.pageImagePointId()).isEmpty();
        assertThat(ATTACHMENT_WITHOUT_PAGE_NUMBER.pageImagePointId()).isEmpty();
    }

    @Test
    void documentKey_shouldBeTheAttachment_elseThePage() {
        assertThat(SHAREPOINT_FILE_PAGE.documentKey()).isEqualTo("item-1");
        assertThat(PAGE_BODY_CHUNK.documentKey()).isEqualTo("111");
    }

    @Test
    void fromPayload_shouldReadAnyContentKindButAnAttachmentAsAPageBody() throws Exception {
        var payload = MAPPER.readTree("{\"pageId\": \"1\", \"contentKind\": \"other\", \"partIndex\": 0, \"folderAncestors\": \"x\"}");

        var part = Part.fromPayload(CONFLUENCE, payload);

        assertThat(part.contentKind()).isEqualTo(ContentKind.PAGE_BODY);
        assertThat(part.attachment()).isFalse();
        assertThat(part.folderAncestors()).isNull();
        assertThat(part.breadcrumb()).isEmpty();
    }

    @Test
    void constructor_shouldCopyTheFolderAncestors() {
        var ancestors = new ArrayList<>(List.of("Specs"));
        var part = new Part(SHAREPOINT, "", "i", "n", "d", "Specs", ancestors, null, "i", "n", null, ATTACHMENT, "n", "b", "t", 1, 1, 0,
                null);

        ancestors.add("Other");

        assertThat(part.folderAncestors()).containsExactly("Specs");
    }
}
