// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.conversion.OfficeConverter.ConversionFailedException;
import org.quaia.conversion.OfficeConverter.ConverterBusyException;
import org.quaia.core.dto.DocumentConversionCall.PageImagesAnswer;
import org.quaia.core.utils.ImageNormalizer;
import org.quaia.core.utils.PdfPageRenderer;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Semaphore;

import static org.quaia.conversion.OfficeConverter.acquireSlot;

/** Renders the first pages of a PDF as PNG images, as the pages of a scanned document, for the models that cannot read a PDF. */
@Singleton
final class PageImageRenderer {
    private static final Logger LOG = LoggerFactory.getLogger(PageImageRenderer.class);
    // A page of A3 at 150 DPI is about 1,750 by 2,480 pixels, well within this cap.
    private static final int MAX_PAGE_IMAGE_DIMENSION = 4096;

    // Each rendering holds a loaded PDF and its page bitmaps in memory and keeps a core busy.
    private static final int MAX_CONCURRENT_RENDERINGS = 2;
    private static final String DOCUMENT_NAME = "PDF";

    private final int maxPages;
    private final Duration timeout;
    private final Semaphore renderingSlots;
    private final PdfPageRenderer renderer;

    @Inject
    PageImageRenderer(@NotNull DocumentConversionConfig config) {
        this(config, new Semaphore(MAX_CONCURRENT_RENDERINGS, true));
    }

    PageImageRenderer(@NotNull DocumentConversionConfig config, @NotNull Semaphore renderingSlots) {
        this.maxPages = config.getMaxPages();
        this.timeout = config.getTimeout();
        this.renderingSlots = renderingSlots;
        this.renderer = new PdfPageRenderer(config.getRenderDpi(), new ImageNormalizer(MAX_PAGE_IMAGE_DIMENSION));
    }

    /**
     * The PNG of each page up to {@code CONVERSION_MAX_PAGES}, {@code null} for a page that cannot be rendered, and the PDF's page count.
     *
     * @throws ConversionFailedException when the content is no readable PDF
     * @throws ConverterBusyException    when no rendering slot frees within the conversion timeout
     */
    @NotNull PageImagesAnswer render(byte @NotNull [] pdf) {
        acquireSlot(renderingSlots, timeout, DOCUMENT_NAME);
        try {
            return renderPages(pdf);
        } finally {
            renderingSlots.release();
        }
    }

    private PageImagesAnswer renderPages(byte[] pdf) {
        PDDocument document;
        try {
            document = Loader.loadPDF(pdf);
        } catch (IOException e) {
            throw new ConversionFailedException("The PDF could not be opened: %s".formatted(e.getMessage()), e);
        }
        try (document) {
            PdfPageRenderer.prepare(document);
            var totalPageCount = document.getNumberOfPages();
            if (totalPageCount > maxPages) {
                LOG.warn("The PDF has {} pages; only the first {} are rendered.", totalPageCount, maxPages);
            }
            var pdfRenderer = new PDFRenderer(document);
            var pages = new ArrayList<byte[]>();
            for (int index = 0; index < Math.min(totalPageCount, maxPages); index++) {
                pages.add(renderer.render(pdfRenderer, document.getPage(index), index).orElse(null));
            }
            return new PageImagesAnswer(pages, totalPageCount);
        } catch (IOException | RuntimeException e) {
            // A malformed PDF surfaces as unchecked exceptions of the parser too; either way it is not rendered.
            throw new ConversionFailedException("Rendering the PDF failed: %s".formatted(e.getMessage()), e);
        }
    }
}
