// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync.confluence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quaia.core.clients.confluence.ConfluenceClient;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluenceAttachment;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluencePage;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.sync.ContentHash;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;
import org.quaia.rag.extraction.DocumentExtractor.ProtectedDocumentException;
import org.quaia.rag.extraction.DocumentExtractor.SkipReason;
import org.quaia.rag.sync.DocumentWrites;
import org.quaia.rag.sync.ItemOutcome;
import org.quaia.rag.sync.confluence.ConfluencePages.ConfluenceFingerprint;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedLinesOf;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.ATTACHMENT;

class ConfluenceAttachmentsTest {
    private static final String SITE = "https://example.atlassian.net";
    private static final String PAGE_URL = "%s/wiki/spaces/DEV/pages/111".formatted(SITE);
    private static final ConfluencePage HOME = new ConfluencePage("111", "Home", "555", 3, "/spaces/DEV/pages/111", null);
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G'};

    private final ConfluenceClient client = mock(ConfluenceClient.class);
    private final DocumentWrites writes = mock(DocumentWrites.class);
    private final DocumentExtractor extractor = mock(DocumentExtractor.class);

    @BeforeEach
    void setUp() {
        when(client.webUrl(anyString())).thenAnswer(call -> "%s/wiki%s".formatted(SITE, call.getArgument(0)));
        when(extractor.skipReason(anyString())).thenReturn(Optional.empty());
    }

    @Test
    void sync_shouldStoreEveryExtractedPage_withTheAttachmentsBreadcrumbChainAndPayload_andThePageImageOnItsFirstPartOnly() {
        var guide = attachment("guide.pdf", 11L, "/download/guide.pdf");
        when(client.downloadAttachment(eq("/download/guide.pdf"), anyInt())).thenReturn("pdf bytes".getBytes(UTF_8));
        var longText = "word ".repeat(100).strip();
        when(extractor.extract("guide.pdf", "pdf bytes".getBytes(UTF_8))).thenReturn(new ExtractedDocument(
                List.of(new PageContent(longText, PNG), new PageContent("", null)), 3));

        var outcome = attachments(Map.of("RAG_CHUNK_MAX_TOKENS", "20")).sync(guide, HOME, null);

        assertThat(outcome).isEqualTo(ItemOutcome.PROCESSED);
        var parts = replacedParts("attachment:att-1");
        var firstPageParts = parts.stream().filter(part -> part.pageNumber() == 1).toList();
        assertThat(firstPageParts).hasSizeGreaterThan(1).allSatisfy(part -> {
            assertThat(part.breadcrumb()).isEqualTo("Home > guide.pdf > page 1 of 3");
            assertThat(part.text()).startsWith("Home > guide.pdf > page 1 of 3\n\nword");
        });
        assertThat(firstPageParts.getFirst().image()).isEqualTo(Base64.getEncoder().encodeToString(PNG));
        assertThat(firstPageParts.subList(1, firstPageParts.size())).allSatisfy(part -> assertThat(part.image()).isNull());
        assertThat(parts.getLast()).isEqualTo(new Part(DocumentSource.CONFLUENCE, "DEV", "111", "Home", null, null, null, PAGE_URL,
                "att-1", "guide.pdf", "application/pdf", ATTACHMENT, "guide.pdf", "Home > guide.pdf > page 2 of 3",
                "Home > guide.pdf > page 2 of 3", 2, 3, 0, null));
    }

    @Test
    void sync_shouldSaveTheAttachmentsFingerprint_withThePointsOfItsNewParts_andReplaceThePreviousPoints() {
        var guide = attachment("guide.md", 5L, "/download/guide.md");
        when(client.downloadAttachment(eq("/download/guide.md"), anyInt())).thenReturn("guide".getBytes(UTF_8));
        when(extractor.extract(anyString(), any())).thenReturn(new ExtractedDocument(List.of(new PageContent("guide", null)), 1));
        var previousPointId = PointId.of(UUID.nameUUIDFromBytes("previous".getBytes(UTF_8)));
        var stored = new ConfluenceFingerprint(0, "old", 3, "111", "Home", "/spaces/DEV/pages/111", "att-1", "guide.md", "text/plain",
                "attachment", List.of(previousPointId));

        attachments(Map.of()).sync(guide, HOME, stored);

        var parts = ArgumentCaptor.forClass(List.class);
        var fingerprint = ArgumentCaptor.forClass(Object.class);
        verify(writes).replaceParts(eq("attachment:att-1"), parts.capture(), eq(List.of(previousPointId)), fingerprint.capture());
        var pointId = ((Part) parts.getValue().getFirst()).pointId();
        assertThat(fingerprint.getValue()).isEqualTo(new ConfluenceFingerprint(1, ContentHash.of("guide".getBytes(UTF_8), "3", "Home",
                "guide.md"), 3, "111", "Home", "/spaces/DEV/pages/111", "att-1", "guide.md", "application/pdf", "attachment",
                List.of(pointId)));
    }

    @Test
    void sync_shouldReadAtMostOneByteOverTheLimit_whenDownloading() {
        var guide = attachment("guide.md", 0L, "/download/guide.md");
        when(client.downloadAttachment("/download/guide.md", 11)).thenReturn(new byte[11]);

        var messages = loggedMessagesOf(ConfluenceAttachments.class,
                () -> assertThat(attachments(Map.of("RAG_MAX_ATTACHMENT_BYTES", "10")).sync(guide, HOME, null))
                        .isEqualTo(ItemOutcome.SKIPPED));

        assertThat(messages).containsExactly(
                "Skipping Confluence item attachment:att-1 in DEV: it is 11 bytes once downloaded, exceeding the 10-byte limit");
        verify(writes, never()).replaceParts(anyString(), any(), any(), any());
    }

    @Test
    void sync_shouldAskForAsManyBytesAsAnArrayHolds_whenTheLimitIsBeyondIt() {
        var guide = attachment("guide.md", 5L, "/download/guide.md");
        when(client.downloadAttachment("/download/guide.md", Integer.MAX_VALUE)).thenReturn("guide".getBytes(UTF_8));
        when(extractor.extract(anyString(), any())).thenReturn(new ExtractedDocument(List.of(new PageContent("guide", null)), 1));

        attachments(Map.of("RAG_MAX_ATTACHMENT_BYTES", String.valueOf(Long.MAX_VALUE - 1))).sync(guide, HOME, null);

        verify(client).downloadAttachment("/download/guide.md", Integer.MAX_VALUE);
    }

    @Test
    void sync_shouldSkipWithTheListedSize_whenTheListingStatesMoreThanTheLimit() {
        var guide = attachment("guide.md", 11L, "/download/guide.md");

        var messages = loggedMessagesOf(ConfluenceAttachments.class,
                () -> assertThat(attachments(Map.of("RAG_MAX_ATTACHMENT_BYTES", "10")).sync(guide, HOME, null))
                        .isEqualTo(ItemOutcome.SKIPPED));

        assertThat(messages).containsExactly(
                "Skipping Confluence item attachment:att-1 in DEV: it is 11 bytes, exceeding the 10-byte limit");
        verify(client, never()).downloadAttachment(anyString(), anyInt());
    }

    @Test
    void sync_shouldDownloadAnAttachmentOfExactlyTheLimit() {
        var guide = attachment("guide.md", 10L, "/download/guide.md");
        when(client.downloadAttachment("/download/guide.md", 11)).thenReturn(new byte[10]);
        when(extractor.extract(anyString(), any())).thenReturn(new ExtractedDocument(List.of(new PageContent("", null)), 1));

        assertThat(attachments(Map.of("RAG_MAX_ATTACHMENT_BYTES", "10")).sync(guide, HOME, null)).isEqualTo(ItemOutcome.PROCESSED);
    }

    @Test
    void sync_shouldSkipAnAttachmentThatNeedsTheUnconfiguredConversionService_withAnError_beforeItsDownload() {
        var book = attachment("book.xlsx", 5L, "/download/book.xlsx");
        when(extractor.skipReason("book.xlsx")).thenReturn(Optional.of(new SkipReason("'.xlsx' needs the service", true)));

        var lines = loggedLinesOf(ConfluenceAttachments.class,
                () -> assertThat(attachments(Map.of()).sync(book, HOME, null)).isEqualTo(ItemOutcome.SKIPPED));

        assertThat(lines).containsExactly("ERROR Skipping Confluence item attachment:att-1 in DEV: '.xlsx' needs the service");
        verify(client, never()).downloadAttachment(anyString(), anyInt());
    }

    @Test
    void sync_shouldSkipAnAttachmentOfATypeThatIsNotIngested_withAWarning() {
        var archive = attachment("archive.zip", 5L, "/download/archive.zip");
        when(extractor.skipReason("archive.zip"))
                .thenReturn(Optional.of(new SkipReason("attachments of type '.zip' are not ingested", false)));

        var lines = loggedLinesOf(ConfluenceAttachments.class,
                () -> assertThat(attachments(Map.of()).sync(archive, HOME, null)).isEqualTo(ItemOutcome.SKIPPED));

        assertThat(lines)
                .containsExactly("WARN Skipping Confluence item attachment:att-1 in DEV: attachments of type '.zip' are not ingested");
    }

    @Test
    void sync_shouldSkipAPasswordProtectedAttachment_withAWarning_withoutStoringIt() {
        var locked = attachment("locked.pdf", 5L, "/download/locked.pdf");
        when(client.downloadAttachment(eq("/download/locked.pdf"), anyInt())).thenReturn("locked".getBytes(UTF_8));
        when(extractor.extract("locked.pdf", "locked".getBytes(UTF_8))).thenThrow(new ProtectedDocumentException());

        var lines = loggedLinesOf(ConfluenceAttachments.class,
                () -> assertThat(attachments(Map.of()).sync(locked, HOME, null)).isEqualTo(ItemOutcome.SKIPPED));

        assertThat(lines).containsExactly("WARN Skipping Confluence item attachment:att-1 in DEV: it is password-protected");
        verify(writes, never()).replaceParts(anyString(), any(), any(), any());
        verify(writes, never()).saveFingerprint(anyString(), any());
    }

    @Test
    void sync_shouldFail_whenTheAttachmentHasNoDownloadLink() {
        var guide = attachment("guide.md", 5L, "");

        assertThatThrownBy(() -> attachments(Map.of()).sync(guide, HOME, null)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Attachment att-1 has no download link.");
    }

    private ConfluenceAttachments attachments(Map<String, String> environment) {
        return new ConfluenceAttachments("DEV", client, writes, extractor, new RagSyncConfig(environment(environment)));
    }

    private static ConfluenceAttachment attachment(String name, Long fileSize, String downloadLink) {
        return new ConfluenceAttachment("att-1", name, "application/pdf", fileSize, 1, downloadLink);
    }

    @SuppressWarnings("unchecked")
    private List<Part> replacedParts(String itemKey) {
        var parts = ArgumentCaptor.forClass(List.class);
        verify(writes).replaceParts(eq(itemKey), parts.capture(), any(), any());
        return (List<Part>) parts.getValue();
    }
}
