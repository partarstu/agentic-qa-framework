// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import org.junit.jupiter.api.Test;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor.ExtractionException;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;

class OfficeTextExtractorTest {
    private final OfficeTextExtractor extractor = new OfficeTextExtractor(new RagSyncConfig(environment(Map.of())));

    @Test
    void extractDocx_shouldJoinTheNonBlankParagraphsIntoOneTextPage() {
        var document = extractor.extractDocx(TestDocuments.docx("First   paragraph", " ", "", "Second paragraph"));

        assertThat(document.totalPageCount()).isEqualTo(1);
        assertThat(document.pages()).singleElement().satisfies(page -> {
            assertThat(page.text()).isEqualTo("First paragraph\nSecond paragraph");
            assertThat(page.image()).isNull();
        });
    }

    @Test
    void extractPptx_shouldGiveOneTextPagePerSlide() {
        var document = extractor.extractPptx(TestDocuments.pptx("First slide", "Second slide"));

        assertThat(document.totalPageCount()).isEqualTo(2);
        assertThat(document.pages()).extracting(PageContent::text).containsExactly("First slide", "Second slide");
        assertThat(document.pages()).allSatisfy(page -> assertThat(page.image()).isNull());
    }

    @Test
    void extractPptx_shouldIngestOnlyThePageLimit_andKeepTheTrueSlideCount() {
        var limited = new OfficeTextExtractor(new RagSyncConfig(environment(Map.of("RAG_MAX_PAGES_PER_DOCUMENT", "1"))));

        var document = limited.extractPptx(TestDocuments.pptx("First slide", "Second slide"));

        assertThat(document.totalPageCount()).isEqualTo(2);
        assertThat(document.pages()).extracting(PageContent::text).containsExactly("First slide");
    }

    @Test
    void extract_shouldFail_whenTheContentIsNoOfficeDocument() {
        assertThatThrownBy(() -> extractor.extractDocx("not a document".getBytes()))
                .isInstanceOf(ExtractionException.class)
                .hasMessageStartingWith("The DOCX could not be read: ");
        assertThatThrownBy(() -> extractor.extractPptx("not a presentation".getBytes()))
                .isInstanceOf(ExtractionException.class)
                .hasMessageStartingWith("The PPTX could not be read: ");
    }
}
