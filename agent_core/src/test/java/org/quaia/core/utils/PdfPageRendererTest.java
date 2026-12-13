// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.form.PDTerminalField;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class PdfPageRendererTest {
    private static final int DPI = 72;

    @Test
    void render_shouldGiveThePageAsAPngAtTheResolution() throws IOException {
        try (var document = new PDDocument()) {
            var page = new PDPage(new PDRectangle(200, 100));
            document.addPage(page);

            var png = new PdfPageRenderer(DPI, new ImageNormalizer(4096)).render(new PDFRenderer(document), page, 0);

            assertThat(png).hasValueSatisfying(bytes -> {
                var image = read(bytes);
                assertThat(image.getWidth()).isEqualTo(200);
                assertThat(image.getHeight()).isEqualTo(100);
            });
        }
    }

    @Test
    void render_shouldGiveNoImageAndLogWhy_whenThePageExceedsThePixelCap() throws IOException {
        try (var document = new PDDocument()) {
            var page = new PDPage(new PDRectangle(200, 100));
            document.addPage(page);
            var renderer = new PdfPageRenderer(DPI, new ImageNormalizer(100));

            var logged = loggedMessagesOf(PdfPageRenderer.class,
                    () -> assertThat(renderer.render(new PDFRenderer(document), page, 0)).isEmpty());

            assertThat(logged).containsExactly("Rendered page 1 exceeds the pixel cap (200x100); it has no image.");
        }
    }

    @Test
    void render_shouldGiveNoImageAndLogWhy_whenTheRenderingFails() throws IOException {
        var pdfRenderer = mock(PDFRenderer.class);
        when(pdfRenderer.renderImageWithDPI(anyInt(), anyFloat(), any(ImageType.class))).thenThrow(new IOException("broken stream"));
        var renderer = new PdfPageRenderer(DPI, new ImageNormalizer(4096));

        var logged = loggedMessagesOf(PdfPageRenderer.class,
                () -> assertThat(renderer.render(pdfRenderer, new PDPage(new PDRectangle(20, 10)), 2)).isEmpty());

        assertThat(logged).containsExactly("Rendering page 3 failed; it has no image.");
    }

    @Test
    void prepare_shouldBuildTheAppearanceOfAFilledInFieldThatHasNone() throws IOException {
        try (var document = Loader.loadPDF(formWithoutAppearance())) {
            var field = (PDTerminalField) document.getDocumentCatalog().getAcroForm().getFields().getFirst();
            assertThat(field.getWidgets().getFirst().getAppearance()).isNull();

            PdfPageRenderer.prepare(document);

            assertThat(field.getWidgets().getFirst().getAppearance().getNormalAppearance()).isNotNull();
        }
    }

    @Test
    void prepare_shouldDoNothing_whenTheDocumentHasNoForm() throws IOException {
        try (var document = new PDDocument()) {
            document.addPage(new PDPage());

            PdfPageRenderer.prepare(document);

            assertThat(document.getDocumentCatalog().getAcroForm(null)).isNull();
        }
    }

    private static BufferedImage read(byte[] png) {
        try {
            return ImageIO.read(new ByteArrayInputStream(png));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A one-page PDF with a filled-in text field that has no appearance stream, only a default appearance. */
    private static byte[] formWithoutAppearance() {
        String[] objects = {
                "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [4 0 R] /DR << /Font << /Helv 5 0 R >> >> >> >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /Annots [4 0 R] >>",
                "<< /Type /Annot /Subtype /Widget /FT /Tx /T (name) /V (value) /DA (/Helv 30 Tf 0 g) /Rect [20 50 280 100] /P 3 0 R >>",
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>"
        };
        var content = new StringBuilder("%PDF-1.7\n");
        var offsets = new int[objects.length];
        for (var index = 0; index < objects.length; index++) {
            offsets[index] = content.length();
            content.append("%d 0 obj\n%s\nendobj\n".formatted(index + 1, objects[index]));
        }
        var xrefOffset = content.length();
        content.append("xref\n0 %d\n0000000000 65535 f \n".formatted(objects.length + 1));
        for (var offset : offsets) {
            content.append("%010d 00000 n \n".formatted(offset));
        }
        content.append("trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n".formatted(objects.length + 1, xrefOffset));
        return content.toString().getBytes(US_ASCII);
    }
}
