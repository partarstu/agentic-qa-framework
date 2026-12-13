// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.quaia.core.integration.ConfluenceDouble.AttachmentListing;
import org.quaia.rag.integration.RagSyncStack.Answer;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.integration.EmbeddingServiceDouble.DOCUMENT_ENDPOINT;
import static org.quaia.rag.integration.RagSyncStack.DOCUMENTS_COLLECTION;
import static org.quaia.rag.integration.RagSyncStack.PAGE_TITLE;
import static org.quaia.rag.integration.RagSyncStack.RENAME_SPACE_KEY;
import static org.quaia.rag.integration.RagSyncStack.SPACE_KEY;

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConfluenceSyncIntegrationTest {
    private RagSyncStack stack;
    private Answer answer;

    @BeforeAll
    void syncTheSpace() {
        stack = new RagSyncStack();
        answer = stack.sync("confluence", Map.of("spaceKey", SPACE_KEY));
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @Test
    void sync_shouldAnswer200_withThePageAndBothAttachmentsProcessed_andCompleted() {
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body().path("details").path("status").asText()).isEqualTo("completed");
        assertThat(answer.body().path("details").path("processedCount").asInt()).isEqualTo(3);
    }

    @Test
    void sync_shouldStoreThePagesChunksWithBreadcrumbsAndItsSpace_afterOneLookupListingAndBodyRead() {
        var chunks = pageChunksOf(SPACE_KEY);

        assertThat(chunks).isNotEmpty().allSatisfy(chunk -> {
            assertThat(chunk.path("spaceKey").asText()).isEqualTo(SPACE_KEY);
            assertThat(chunk.path("documentName").asText()).isEqualTo(PAGE_TITLE);
            assertThat(chunk.path("breadcrumb").asText()).contains(PAGE_TITLE);
        });
        assertThat(chunkWithBreadcrumb(chunks, "Password Reset Requirements > Reset Link Policy").path("text").asText().toLowerCase())
                .contains("reset link stays valid for 30 minutes");
        assertThat(stack.qdrant.collections()).contains(DOCUMENTS_COLLECTION);
        assertThat(stack.confluence.spaceLookups()).contains(SPACE_KEY);
        assertThat(stack.confluence.pageListingCount()).isPositive();
        assertThat(stack.confluence.pageReads()).contains("6606");
    }

    @Test
    void sync_shouldStoreBothAttachmentsAsPageRecords_withTheirChainAndImage_afterDownloadingThem() {
        var pdf = attachmentPart("reset-policy.pdf");
        var image = attachmentPart("flow-diagram.png");

        assertThat(pdf.path("pageNumber").asInt()).isEqualTo(1);
        assertThat(pdf.path("pageCount").asInt()).isEqualTo(1);
        assertThat(pdf.path("text").asText()).contains("Password Reset Requirements > reset-policy.pdf > page 1 of 1",
                "links expire after 60 minutes");
        assertThat(pdf.path("image").asText()).isNotEmpty();
        assertThat(image.path("pageNumber").asInt()).isEqualTo(1);
        assertThat(image.path("pageCount").asInt()).isEqualTo(1);
        assertThat(image.path("image").asText()).isNotEmpty();
        assertThat(stack.confluence.downloadedFileNames()).contains("reset-policy.pdf", "flow-diagram.png");
    }

    @Test
    void sync_shouldReembedNothing_whenTheUnchangedSpaceIsSyncedAgain() {
        int embeddingCallsBefore = stack.embeddingService.embeddingCalls(DOCUMENT_ENDPOINT).size();

        var second = stack.sync("confluence", Map.of("spaceKey", SPACE_KEY));

        assertThat(second.status()).isEqualTo(200);
        assertThat(second.body().path("details").path("processedCount").asInt()).isZero();
        assertThat(stack.embeddingService.embeddingCalls(DOCUMENT_ENDPOINT)).hasSize(embeddingCallsBefore);
    }

    @Test
    void sync_shouldKeepSiblingSectionsSiblings_quoteABox_linkEveryPartAbsolutely_andListAttachmentsInAnAcceptedOrder() {
        var chunks = pageChunksOf(SPACE_KEY);

        assertThat(chunks).extracting(chunk -> chunk.path("breadcrumb").asText()).contains(
                "Password Reset Requirements > Reset Link Policy", "Password Reset Requirements > Security Considerations",
                "Password Reset Requirements > Rate Limits");
        assertThat(chunkWithBreadcrumb(chunks, "Password Reset Requirements > Security Considerations").path("text").asText())
                .contains("> Reset links are single-use and bound to the requesting session.");
        assertThat(chunks).extracting(chunk -> chunk.path("pageUrl").asText()).containsOnly(
                "%s/wiki/spaces/HARNESSDOC/pages/6606".formatted(stack.confluence.baseUrl()));
        assertThat(stack.confluence.attachmentListings()).isNotEmpty().extracting(AttachmentListing::sort).containsOnly("created-date");
    }

    @Test
    void sync_shouldProcessARenamedPageAndAttachmentAgain_underTheirNewNames() {
        assertThat(syncRenameSpace().path("status").asText()).isEqualTo("completed");
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        var pageTitle = "Renamed Page %s".formatted(suffix);
        var attachmentName = "renamed-%s.txt".formatted(suffix);
        stack.renameInRenameSpace(pageTitle, attachmentName);

        var details = syncRenameSpace();

        assertThat(details.path("status").asText()).isEqualTo("completed");
        assertThat(details.path("processedCount").asInt()).isEqualTo(3);
        var renamed = stack.payloads(DOCUMENTS_COLLECTION).stream()
                .filter(payload -> payload.path("pageTitle").asText().equals(pageTitle))
                .toList();
        var body = first(renamed, payload -> payload.path("contentKind").asText().equals("page_body"));
        assertThat(body.path("breadcrumb").asText()).isEqualTo("%s > Section".formatted(pageTitle));
        assertThat(body.path("text").asText()).startsWith(body.path("breadcrumb").asText());
        var chain = "%s > %s > page 1 of 1".formatted(pageTitle, attachmentName);
        var attachment = first(renamed, payload -> payload.path("attachmentName").asText().equals(attachmentName));
        assertThat(attachment.path("breadcrumb").asText()).isEqualTo(chain);
        assertThat(attachment.path("text").asText()).startsWith(chain);
        assertThat(attachment.path("documentName").asText()).isEqualTo(attachmentName);
        var workbookChain = "%s > limits.xls > page 1 of 2".formatted(pageTitle);
        var workbook = first(renamed, payload -> payload.path("attachmentName").asText().equals("limits.xls")
                && payload.path("pageNumber").asInt() == 1);
        assertThat(workbook.path("breadcrumb").asText()).isEqualTo(workbookChain);
        assertThat(workbook.path("text").asText()).startsWith(workbookChain);
    }

    @Test
    void sync_shouldIngestALegacyWorkbookSheetBySheet_withTheFullTextOfItsCells() {
        assertThat(syncRenameSpace().path("status").asText()).isEqualTo("completed");

        var sheets = stack.payloads(DOCUMENTS_COLLECTION).stream()
                .filter(payload -> payload.path("attachmentName").asText().equals("limits.xls"))
                .toList();

        assertThat(sheets).extracting(sheet -> sheet.path("pageNumber").asInt()).containsExactlyInAnyOrder(1, 2);
        assertThat(first(sheets, sheet -> sheet.path("pageNumber").asInt() == 1).path("text").asText())
                .contains("Reset requests allowed per hour for one account");
        assertThat(first(sheets, sheet -> sheet.path("pageNumber").asInt() == 2).path("text").asText())
                .contains("Reset link validity window in minutes");
        assertThat(sheets).allSatisfy(sheet -> {
            assertThat(sheet.path("pageCount").asInt()).isEqualTo(2);
            assertThat(sheet.path("image").asText("")).isEmpty();
        });
    }

    @Test
    void sync_shouldAnswer409_whileTheOrchestratorHoldsTheSpacesLock_andRunForTheHoldersToken() {
        var token = stack.acquireLock("confluence", SPACE_KEY);

        var refused = stack.sync("confluence", Map.of("spaceKey", SPACE_KEY));
        var holder = stack.sync("confluence", Map.of("spaceKey", SPACE_KEY, "lockToken", token));

        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.body().path("detail").asText()).isNotBlank();
        assertThat(holder.status()).isEqualTo(200);
        assertThat(holder.body().path("details").path("status").asText()).isEqualTo("completed");
    }

    private JsonNode syncRenameSpace() {
        var renameAnswer = stack.sync("confluence", Map.of("spaceKey", RENAME_SPACE_KEY));
        assertThat(renameAnswer.status()).isEqualTo(200);
        return renameAnswer.body().path("details");
    }

    private List<JsonNode> pageChunksOf(String spaceKey) {
        return stack.payloads(DOCUMENTS_COLLECTION).stream()
                .filter(payload -> payload.path("contentKind").asText().equals("page_body"))
                .filter(payload -> payload.path("spaceKey").asText().equals(spaceKey))
                .toList();
    }

    private JsonNode attachmentPart(String attachmentName) {
        return first(stack.payloads(DOCUMENTS_COLLECTION), payload -> payload.path("contentKind").asText().equals("attachment")
                && payload.path("attachmentName").asText().equals(attachmentName));
    }

    private static JsonNode chunkWithBreadcrumb(List<JsonNode> chunks, String breadcrumb) {
        return first(chunks, chunk -> chunk.path("breadcrumb").asText().equals(breadcrumb));
    }

    private static JsonNode first(List<JsonNode> payloads, Predicate<JsonNode> condition) {
        return payloads.stream().filter(condition).findFirst()
                .orElseThrow(() -> new AssertionError("No stored payload matches among %s".formatted(payloads)));
    }
}
