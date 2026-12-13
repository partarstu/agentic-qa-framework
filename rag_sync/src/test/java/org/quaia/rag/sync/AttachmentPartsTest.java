// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;
import org.quaia.rag.sync.AttachmentParts.Identity;

import java.util.Arrays;
import java.util.List;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.ATTACHMENT;
import static org.quaia.core.clients.vector.DocumentPage.DocumentSource.CONFLUENCE;
import static org.quaia.core.clients.vector.DocumentPage.DocumentSource.SHAREPOINT;

class AttachmentPartsTest {
    private static final int SMALL_BUDGET = 20 * 4;
    private static final int DEFAULT_BUDGET = 512 * 4;
    private static final byte[] PNG = "png".getBytes(US_ASCII);
    private static final Identity CONFLUENCE_ATTACHMENT = Identity.confluence("DEV", "111", "Home", "https://wiki/spaces/DEV/pages/111",
            "att-9", "guide.pdf", "application/pdf");

    @Test
    void of_shouldSplitThePageTextByTheBudget_andKeepTheImageOnPartZeroOnly() {
        var document = new ExtractedDocument(List.of(new PageContent("word ".repeat(100), PNG)), 3);

        var parts = AttachmentParts.of(CONFLUENCE_ATTACHMENT, document, SMALL_BUDGET);

        var breadcrumb = "Home > guide.pdf > page 1 of 3";
        assertThat(parts).hasSize(12).allSatisfy(part -> {
            assertThat(part.pageCount()).isEqualTo(3);
            assertThat(part.pageNumber()).isEqualTo(1);
            assertThat(part.breadcrumb()).isEqualTo(breadcrumb);
        });
        assertThat(parts).extracting(Part::partIndex).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
        assertThat(parts.getFirst().text()).isEqualTo("%s\n\n%s".formatted(breadcrumb, "word ".repeat(9).strip()));
        assertThat(parts.getLast().text()).isEqualTo("%s\n\nword ".formatted(breadcrumb));
        assertThat(parts.getFirst().image()).isEqualTo("cG5n");
        assertThat(parts.subList(1, parts.size())).allSatisfy(part -> assertThat(part.image()).isNull());
    }

    @Test
    void of_shouldGiveAnEmptyPageOnePartHoldingOnlyItsBreadcrumb() {
        var document = new ExtractedDocument(List.of(new PageContent("first", null), new PageContent("", PNG)), 2);

        var parts = AttachmentParts.of(CONFLUENCE_ATTACHMENT, document, DEFAULT_BUDGET);

        assertThat(parts).extracting(Part::text)
                .containsExactly("Home > guide.pdf > page 1 of 2\n\nfirst", "Home > guide.pdf > page 2 of 2");
        assertThat(parts).extracting(Part::pageNumber).containsExactly(1, 2);
        assertThat(parts).extracting(Part::partIndex).containsExactly(0, 0);
        assertThat(parts).extracting(Part::image).containsExactly(null, "cG5n");
    }

    @Test
    void of_shouldCarryThePayloadOfAConfluenceAttachment() {
        var parts = AttachmentParts.of(CONFLUENCE_ATTACHMENT, new ExtractedDocument(List.of(new PageContent("text", null)), 5),
                DEFAULT_BUDGET);

        assertThat(parts).containsExactly(new Part(CONFLUENCE, "DEV", "111", "Home", null, null, null, "https://wiki/spaces/DEV/pages/111",
                "att-9", "guide.pdf", "application/pdf", ATTACHMENT, "guide.pdf", "Home > guide.pdf > page 1 of 5",
                "Home > guide.pdf > page 1 of 5\n\ntext", 1, 5, 0, null));
    }

    @Test
    void of_shouldCarryThePayloadOfASharePointFile_withItsPathFromTheDriveRoot() {
        var identity = Identity.sharePoint("item-1", "spec.docx", "drive-1", "Specs/Archive", null);

        var parts = AttachmentParts.of(identity, new ExtractedDocument(List.of(new PageContent("x", null)), 1), DEFAULT_BUDGET);

        assertThat(parts).containsExactly(new Part(SHAREPOINT, "", "item-1", "spec.docx", "drive-1", "Specs/Archive",
                List.of("Specs", "Specs/Archive"), null, "item-1", "spec.docx", null, ATTACHMENT, "spec.docx",
                "Specs/Archive/spec.docx > page 1 of 1", "Specs/Archive/spec.docx > page 1 of 1\n\nx", 1, 1, 0, null));
    }

    @Test
    void of_shouldStartTheBreadcrumbOfAFileAtTheDriveRootWithItsName() {
        var identity = Identity.sharePoint("item-2", "root.pdf", "drive-1", "", "application/pdf");

        var parts = AttachmentParts.of(identity, new ExtractedDocument(List.of(new PageContent("x", null)), 1), DEFAULT_BUDGET);

        assertThat(parts.getFirst().breadcrumb()).isEqualTo("root.pdf > page 1 of 1");
        assertThat(parts.getFirst().folderAncestors()).isEmpty();
        assertThat(parts.getFirst().folderPath()).isEmpty();
    }

    @Test
    void of_shouldYieldNoParts_whenNoPageWasExtracted() {
        assertThat(AttachmentParts.of(CONFLUENCE_ATTACHMENT, new ExtractedDocument(List.of(), 4), DEFAULT_BUDGET)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "Specs|Specs",
            "Specs/Archive/2024|Specs,Specs/Archive,Specs/Archive/2024",
            "a//b|a,a/,a//b"
    })
    void folderAncestors_shouldListEveryPrefixOfTheFolderPath(String folderPath, String ancestors) {
        assertThat(Identity.folderAncestors(folderPath)).containsExactlyElementsOf(Arrays.asList(ancestors.split(",")));
    }

    @Test
    void folderAncestors_shouldBeEmpty_forTheDriveRoot() {
        assertThat(Identity.folderAncestors("")).isEmpty();
    }
}
