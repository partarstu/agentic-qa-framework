// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import jakarta.inject.Singleton;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.jetbrains.annotations.NotNull;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.content.UnicodeWhitespace;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedText;
import org.quaia.rag.extraction.DocumentExtractor.ExtractionException;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import static java.util.stream.Collectors.joining;

/** The text-only readers of DOCX and PPTX, used when the office conversion is unavailable or fails: no page images, no OCR. */
@Singleton
final class OfficeTextExtractor {
    private final int maxPages;

    OfficeTextExtractor(@NotNull RagSyncConfig config) {
        this.maxPages = config.getMaxPagesPerDocument();
    }

    /** Reads the non-blank body paragraphs of a DOCX as one page. */
    @NotNull ExtractedDocument extractDocx(byte @NotNull [] content) {
        try (var document = new XWPFDocument(new ByteArrayInputStream(content))) {
            var text = document.getParagraphs().stream()
                    .map(XWPFParagraph::getText)
                    .filter(paragraph -> !UnicodeWhitespace.strip(paragraph).isEmpty())
                    .collect(joining("\n"));
            return ExtractedDocument.singlePage(ExtractedText.normalize(text));
        } catch (IOException | RuntimeException e) {
            // POI reports a damaged or foreign file with unchecked exceptions too; either way the document is not ingested.
            throw new ExtractionException("The DOCX could not be read: %s".formatted(e.getMessage()), e);
        }
    }

    /** Reads the text frames of each PPTX slide as one page, up to the page limit. */
    @NotNull ExtractedDocument extractPptx(byte @NotNull [] content) {
        try (var presentation = new XMLSlideShow(new ByteArrayInputStream(content))) {
            var slides = presentation.getSlides();
            var pages = slides.stream()
                    .limit(maxPages)
                    .map(slide -> PageContent.textOnly(ExtractedText.normalize(slideText(slide))))
                    .toList();
            return new ExtractedDocument(pages, slides.size());
        } catch (IOException | RuntimeException e) {
            // POI reports a damaged or foreign file with unchecked exceptions too; either way the presentation is not ingested.
            throw new ExtractionException("The PPTX could not be read: %s".formatted(e.getMessage()), e);
        }
    }

    private static String slideText(XSLFSlide slide) {
        return slide.getShapes().stream()
                .filter(XSLFTextShape.class::isInstance)
                .map(XSLFTextShape.class::cast)
                .map(XSLFTextShape::getText)
                .collect(joining("\n"));
    }
}
