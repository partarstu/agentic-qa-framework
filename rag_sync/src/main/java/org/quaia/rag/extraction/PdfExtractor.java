// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import jakarta.inject.Singleton;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDInlineImage;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.utils.ImageNormalizer;
import org.quaia.core.utils.PdfPageRenderer;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.content.UnicodeWhitespace;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedText;
import org.quaia.rag.extraction.DocumentExtractor.ExtractionException;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;
import org.quaia.rag.extraction.DocumentExtractor.ProtectedDocumentException;
import org.quaia.rag.extraction.PdfExtractor.EmbeddedImages.EmbeddedImage;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.quaia.core.utils.ImageNormalizer.MAX_DECODED_PIXELS;

/** Reads a PDF page by page: its native text, a PNG rendering, and OCR where the page is image-only or embeds images. */
@Singleton
final class PdfExtractor {
    private static final Logger LOG = LoggerFactory.getLogger(PdfExtractor.class);
    private static final String EMBEDDED_IMAGE_TEXT_HEADING = "[embedded image text]";

    private final int maxPages;
    private final int ocrTextThreshold;
    private final Ocr ocr;
    private final ImageNormalizer normalizer;
    private final PdfPageRenderer pageRenderer;

    PdfExtractor(@NotNull RagSyncConfig config, @NotNull Ocr ocr, @NotNull ImageNormalizer normalizer,
                 @NotNull PdfPageRenderer pageRenderer) {
        this.maxPages = config.getMaxPagesPerDocument();
        this.ocrTextThreshold = config.getOcrTextThresholdCharacters();
        this.ocr = ocr;
        this.normalizer = normalizer;
        this.pageRenderer = pageRenderer;
    }

    /**
     * Reads the pages of the PDF up to the page limit.
     *
     * @throws ProtectedDocumentException when the PDF needs a password to open
     * @throws ExtractionException        when the PDF cannot be read
     */
    @NotNull ExtractedDocument extract(byte @NotNull [] content) {
        PDDocument document;
        try {
            document = Loader.loadPDF(content);
        } catch (InvalidPasswordException e) {
            throw new ProtectedDocumentException(e);
        } catch (IOException e) {
            throw new ExtractionException("The PDF could not be opened: %s".formatted(e.getMessage()), e);
        }
        try (document) {
            PdfPageRenderer.prepare(document);
            var totalPageCount = document.getNumberOfPages();
            var renderer = new PDFRenderer(document);
            var textStripper = new PDFTextStripper();
            textStripper.setLineSeparator("\n");
            var pages = new ArrayList<PageContent>();
            for (var index = 0; index < Math.min(totalPageCount, maxPages); index++) {
                pages.add(page(document, renderer, textStripper, index));
            }
            return new ExtractedDocument(pages, totalPageCount);
        } catch (IOException | RuntimeException e) {
            // A malformed PDF surfaces as unchecked exceptions of the parser too; either way the document is not ingested.
            throw new ExtractionException("PDF extraction failed: %s".formatted(e.getMessage()), e);
        }
    }

    private PageContent page(PDDocument document, PDFRenderer renderer, PDFTextStripper textStripper, int index) throws IOException {
        textStripper.setStartPage(index + 1);
        textStripper.setEndPage(index + 1);
        var nativeText = textStripper.getText(document);
        var page = document.getPage(index);
        var image = pageRenderer.render(renderer, page, index).orElse(null);
        var text = image == null ? ExtractedText.normalizePage(nativeText) : textWithOcr(page, nativeText, image);
        return new PageContent(text, image);
    }

    // The page numbers are dropped from the page's own text, before the recognized text of its embedded images is appended.
    private String textWithOcr(PDPage page, String nativeText, byte[] pageImage) {
        var stripped = UnicodeWhitespace.strip(nativeText);
        if (stripped.codePointCount(0, stripped.length()) < ocrTextThreshold) {
            var recognized = ocr.extractText(pageImage);
            return ExtractedText.normalizePage(recognized.isEmpty() ? nativeText : recognized);
        }
        var pageText = ExtractedText.normalizePage(nativeText);
        var embeddedTexts = embeddedImageTexts(page);
        if (embeddedTexts.isEmpty()) {
            return pageText;
        }
        var embeddedText = ExtractedText.normalize(String.join("\n", embeddedTexts));
        return UnicodeWhitespace.strip("%s\n\n%s\n%s".formatted(pageText, EMBEDDED_IMAGE_TEXT_HEADING, embeddedText));
    }

    private List<String> embeddedImageTexts(PDPage page) {
        var texts = new ArrayList<String>();
        try {
            var seenDigests = new HashSet<String>();
            for (var image : EmbeddedImages.of(page)) {
                if (seenDigests.add(image.digest())) {
                    embeddedImagePng(image).map(ocr::extractText).filter(text -> !text.isEmpty()).ifPresent(texts::add);
                }
            }
        } catch (IOException | RuntimeException e) {
            // The texts recognized before the failure stay, as the native text does.
            LOG.warn("Embedded-image OCR failed on one page; native text is kept.", e);
        }
        return texts;
    }

    private Optional<byte[]> embeddedImagePng(EmbeddedImage embedded) {
        var image = embedded.image();
        if ((long) image.getWidth() * image.getHeight() > MAX_DECODED_PIXELS) {
            LOG.warn("An embedded image exceeds the pixel cap ({}x{}); it is not OCR'd.", image.getWidth(), image.getHeight());
            return Optional.empty();
        }
        try {
            return Optional.of(normalizer.toPng(image.getImage()));
        } catch (IOException | RuntimeException e) {
            // An image the decoder cannot read safely is left out; the page keeps its other text.
            LOG.warn("An embedded image could not be decoded safely; it is not OCR'd.", e);
            return Optional.empty();
        }
    }

    /** Collects the images a PDF page draws, in drawing order, form XObjects and inline images included. */
    static final class EmbeddedImages extends PDFStreamEngine {
        private static final int MAX_FORM_DEPTH = 15;
        private static final String DRAW_OBJECT = "Do";
        private static final String BEGIN_INLINE_IMAGE = "BI";

        private final List<EmbeddedImage> images = new ArrayList<>();
        private int formDepth;

        /**
         * One placement of an image.
         *
         * @param digest the SHA-256 of the image's stream data, equal for every placement of the same image
         */
        record EmbeddedImage(@NotNull PDImage image, @NotNull String digest) {
        }

        private EmbeddedImages() {
        }

        static @NotNull List<EmbeddedImage> of(@NotNull PDPage page) throws IOException {
            var collector = new EmbeddedImages();
            collector.processPage(page);
            return List.copyOf(collector.images);
        }

        @Override
        protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
            switch (operator.getName()) {
                case DRAW_OBJECT -> drawObject(operands);
                case BEGIN_INLINE_IMAGE -> images.add(new EmbeddedImage(
                        new PDInlineImage(operator.getImageParameters(), operator.getImageData(), getResources()),
                        sha256(operator.getImageData())));
                default -> super.processOperator(operator, operands);
            }
        }

        private void drawObject(List<COSBase> operands) throws IOException {
            if (operands.isEmpty() || !(operands.getFirst() instanceof COSName name)) {
                return;
            }
            switch (getResources().getXObject(name)) {
                case PDImageXObject image -> {
                    try (var data = image.getCOSObject().createRawInputStream()) {
                        images.add(new EmbeddedImage(image, sha256(data.readAllBytes())));
                    }
                }
                case PDFormXObject form when formDepth < MAX_FORM_DEPTH -> {
                    formDepth++;
                    try {
                        showForm(form);
                    } finally {
                        formDepth--;
                    }
                }
                case null, default -> {
                    // A form nested deeper than the limit, or another kind of object, holds no image to read.
                }
            }
        }

        private static String sha256(byte[] data) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("Every Java runtime provides SHA-256", e);
            }
        }
    }
}
