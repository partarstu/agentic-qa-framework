// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.fixup.processor.AcroFormDefaultsProcessor;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField;
import org.apache.pdfbox.pdmodel.interactive.form.PDTerminalField;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/** Renders the pages of a loaded PDF as PNG images at one resolution, within the pixel cap of its image normalizer. */
public final class PdfPageRenderer {
    private static final Logger LOG = LoggerFactory.getLogger(PdfPageRenderer.class);
    private static final float POINTS_PER_INCH = 72;
    private static final int QUARTER_TURN_DEGREES = 90;

    private final int dpi;
    private final ImageNormalizer normalizer;

    public PdfPageRenderer(int dpi, @NotNull ImageNormalizer normalizer) {
        this.dpi = dpi;
        this.normalizer = normalizer;
    }

    /** Builds the appearance of every filled-in form field that has none, since a field is rendered only through its appearance. */
    public static void prepare(@NotNull PDDocument document) {
        // The defaults (a form-level default appearance and its fonts) are applied; the appearance generation runs per field below.
        new AcroFormDefaultsProcessor(document).process();
        var form = document.getDocumentCatalog().getAcroForm(null);
        if (form == null) {
            return;
        }
        for (var field : form.getFieldTree()) {
            // A signature field has no value to draw; its appearance, when it has one, is rendered as it is.
            if (field instanceof PDTerminalField terminal && !(field instanceof PDSignatureField) && hasWidgetWithoutAppearance(terminal)) {
                refreshAppearance(form, terminal);
            }
        }
    }

    private static void refreshAppearance(PDAcroForm form, PDTerminalField field) {
        try {
            form.refreshAppearances(List.of(field));
        } catch (IOException | RuntimeException e) {
            // A field the library cannot draw is left out of the rendering; the rest of the document is still read.
            LOG.warn("The form field '{}' could not be drawn; the page is rendered without it.", field.getFullyQualifiedName(), e);
        }
    }

    private static boolean hasWidgetWithoutAppearance(PDTerminalField field) {
        return field.getWidgets().stream()
                .anyMatch(widget -> widget.getAppearance() == null || widget.getAppearance().getNormalAppearance() == null);
    }

    /** The PNG of the page at the given index, empty when the page exceeds the pixel cap or cannot be rendered, which is logged. */
    public @NotNull Optional<byte[]> render(@NotNull PDFRenderer renderer, @NotNull PDPage page, int index) {
        var scale = dpi / POINTS_PER_INCH;
        var box = page.getCropBox();
        var isQuarterTurned = page.getRotation() % (2 * QUARTER_TURN_DEGREES) != 0;
        var width = (long) Math.rint((isQuarterTurned ? box.getHeight() : box.getWidth()) * scale);
        var height = (long) Math.rint((isQuarterTurned ? box.getWidth() : box.getHeight()) * scale);
        if (!normalizer.fitsRenderingCap(width, height)) {
            LOG.warn("Rendered page {} exceeds the pixel cap ({}x{}); it has no image.", index + 1, width, height);
            return Optional.empty();
        }
        try {
            return Optional.of(normalizer.toPng(renderer.renderImageWithDPI(index, dpi, ImageType.RGB)));
        } catch (IOException | RuntimeException e) {
            // A page that cannot be rendered has no image, whatever the renderer failed on; the other pages are still rendered.
            LOG.warn("Rendering page {} failed; it has no image.", index + 1, e);
            return Optional.empty();
        }
    }
}
