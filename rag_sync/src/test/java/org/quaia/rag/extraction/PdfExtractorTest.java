// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.utils.ImageNormalizer;
import org.quaia.core.utils.PdfPageRenderer;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor.ExtractionException;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;
import org.quaia.rag.extraction.DocumentExtractor.ProtectedDocumentException;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;

import javax.imageio.ImageIO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.rag.extraction.TestDocuments.PASSWORD;

@ExtendWith(MockitoExtension.class)
class PdfExtractorTest {
    private static final String LONG_NATIVE_TEXT = "This native text is comfortably above the OCR threshold.";

    @Mock
    private Ocr ocr;

    private PdfExtractor extractor;

    @BeforeEach
    void setUp() {
        lenient().when(ocr.extractText(any())).thenReturn("");
        extractor = extractorWith(Map.of());
    }

    private PdfExtractor extractorWith(Map<String, String> environment) {
        var config = new RagSyncConfig(environment(environment));
        var normalizer = new ImageNormalizer(config.getMaxImageDimension());
        return new PdfExtractor(config, ocr, normalizer, new PdfPageRenderer(config.getRenderDpi(), normalizer));
    }

    @Test
    void extract_shouldGiveTheNativeTextAndAPngRenderingOfEachPage() throws IOException {
        var pdf = TestDocuments.pdf("First page native text is long enough.", "Second page native text is long enough.");

        var document = extractor.extract(pdf);

        assertThat(document.totalPageCount()).isEqualTo(2);
        assertThat(document.pages()).extracting(PageContent::text)
                .containsExactly("First page native text is long enough.", "Second page native text is long enough.");
        assertThat(document.pages()).allSatisfy(page -> assertThat(page.image()).startsWith(0x89, 'P', 'N', 'G'));
        var rendering = decode(document.pages().getFirst().image());
        assertThat(rendering.getWidth()).isCloseTo(1275, within(1));
        assertThat(rendering.getHeight()).isCloseTo(1650, within(1));
        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldRenderAtTheConfiguredResolution() throws IOException {
        var document = extractorWith(Map.of("RAG_RENDER_DPI", "72")).extract(TestDocuments.pdf(LONG_NATIVE_TEXT));

        var rendering = decode(document.pages().getFirst().image());
        assertThat(rendering.getWidth()).isCloseTo(612, within(1));
        assertThat(rendering.getHeight()).isCloseTo(792, within(1));
    }

    @Test
    void extract_shouldIngestOnlyThePageLimit_andKeepTheTruePageCount() {
        var limited = extractorWith(Map.of("RAG_MAX_PAGES_PER_DOCUMENT", "1"));

        var document = limited.extract(TestDocuments.pdf("First long native page.", "Second long native page."));

        assertThat(document.totalPageCount()).isEqualTo(2);
        assertThat(document.pages()).singleElement().satisfies(page -> assertThat(page.text()).isEqualTo("First long native page."));
    }

    @Test
    void extract_shouldJoinAWordHyphenatedAcrossLines_andDropPageNumberLines() {
        var document = extractor.extract(TestDocuments.pdf("Reset links expire after a hyphen-\nated delay.\n12"));

        assertThat(document.pages().getFirst().text()).isEqualTo("Reset links expire after a hyphenated delay.");
    }

    @Test
    void extract_shouldKeepALineOfDigitsInsideThePage_andDropOnlyTheFirstAndTheLast() {
        var document = extractor.extract(TestDocuments.pdf("3\nApproval matrix applies.\n42\n17"));

        assertThat(document.pages().getFirst().text()).isEqualTo("Approval matrix applies.\n42");
    }

    @Test
    void extract_shouldDropThePageNumberOfTheNativeText_beforeTheEmbeddedImageText() {
        when(ocr.extractText(any())).thenReturn("embedded\n7");

        var page = extractor.extract(TestDocuments.pdfWithEmbeddedImages("%s\n12".formatted(LONG_NATIVE_TEXT), 1, 0)).pages().getFirst();

        assertThat(page.text()).isEqualTo("%s\n\n[embedded image text]\nembedded\n7".formatted(LONG_NATIVE_TEXT));
    }

    @Test
    void extract_shouldRefuseAPdfThatNeedsAPasswordToOpen() {
        assertThatThrownBy(() -> extractor.extract(TestDocuments.encryptedPdf(PASSWORD, "Locked")))
                .isInstanceOf(ProtectedDocumentException.class)
                .hasCauseInstanceOf(InvalidPasswordException.class);
    }

    @Test
    void extract_shouldReadAPdfThatRestrictsCopyingAndPrinting_butOpensWithoutAPassword() {
        var document = extractor.extract(TestDocuments.encryptedPdf("", "Restricted but readable"));

        assertThat(document.pages()).singleElement().satisfies(page -> {
            assertThat(page.text()).isEqualTo("Restricted but readable");
            assertThat(page.image()).isNotNull();
        });
    }

    @Test
    void extract_shouldKeepTheTextWithoutAnImage_whenThePageExceedsThePixelCap() {
        var capped = extractorWith(Map.of("RAG_MAX_IMAGE_DIMENSION", "100"));

        var logged = loggedMessagesOf(PdfPageRenderer.class, () -> {
            var page = capped.extract(TestDocuments.pdf("Native text is kept without an image.")).pages().getFirst();

            assertThat(page.text()).isEqualTo("Native text is kept without an image.");
            assertThat(page.image()).isNull();
        });

        assertThat(logged).containsExactly("Rendered page 1 exceeds the pixel cap (1275x1650); it has no image.");
        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldKeepTheTextWithoutAnImage_whenTheRenderingFails() {
        var oversized = extractorWith(Map.of("RAG_RENDER_DPI", "40000", "RAG_MAX_IMAGE_DIMENSION", "600000"));

        var logged = loggedMessagesOf(PdfPageRenderer.class, () -> {
            var page = oversized.extract(TestDocuments.pdf(LONG_NATIVE_TEXT)).pages().getFirst();

            assertThat(page.text()).isEqualTo(LONG_NATIVE_TEXT);
            assertThat(page.image()).isNull();
        });

        assertThat(logged).containsExactly("Rendering page 1 failed; it has no image.");
        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldFailWithTheOpeningMessage_whenTheContentIsNoPdf() {
        assertThatThrownBy(() -> extractor.extract("not a pdf".getBytes()))
                .isInstanceOf(ExtractionException.class)
                .hasMessageStartingWith("The PDF could not be opened: ");
    }

    @Test
    void extract_shouldFailWithTheExtractionMessage_whenAPageCannotBeRead() {
        assertThatThrownBy(() -> extractor.extract(TestDocuments.pdfWithMissingPage()))
                .isInstanceOf(ExtractionException.class)
                .hasMessageStartingWith("PDF extraction failed: ");
    }

    @Test
    void extract_shouldOcrAnImageOnlyPageFromItsRendering() {
        when(ocr.extractText(any())).thenReturn("scanned text");

        var page = extractor.extract(TestDocuments.pdf("")).pages().getFirst();

        assertThat(page.text()).isEqualTo("scanned text");
        verify(ocr).extractText(page.image());
    }

    @Test
    void extract_shouldKeepTheShortNativeText_whenOcrOfAnImageOnlyPageGivesNothing() {
        var page = extractor.extract(TestDocuments.pdf("Short text")).pages().getFirst();

        assertThat(page.text()).isEqualTo("Short text");
        verify(ocr, times(1)).extractText(any());
    }

    @Test
    void extract_shouldCountTheThresholdOnTheStrippedNativeText() {
        var threshold = extractorWith(Map.of("RAG_OCR_TEXT_THRESHOLD_CHARACTERS", "10"));

        threshold.extract(TestDocuments.pdf("exactly10!"));

        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldOcrARepeatedEmbeddedImageOnce_andAppendItsTextToTheNativeText() {
        when(ocr.extractText(any())).thenReturn("embedded");

        var page = extractor.extract(TestDocuments.pdfWithEmbeddedImages(LONG_NATIVE_TEXT, 2, 0)).pages().getFirst();

        assertThat(page.text()).isEqualTo("%s\n\n[embedded image text]\nembedded".formatted(LONG_NATIVE_TEXT));
        verify(ocr, times(1)).extractText(any());
    }

    @Test
    void extract_shouldNotOcrAnEmbeddedImageOverTheDecodingPixelLimit() {
        var logged = loggedMessagesOf(PdfExtractor.class, () -> {
            var page = extractor.extract(TestDocuments.pdfWithEmbeddedImages(LONG_NATIVE_TEXT, 1, 10_000)).pages().getFirst();

            assertThat(page.text()).isEqualTo(LONG_NATIVE_TEXT);
        });

        assertThat(logged).containsExactly("An embedded image exceeds the pixel cap (10000x10000); it is not OCR'd.");
        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldSkipAnEmbeddedImageThatCannotBeDecoded() {
        var logged = loggedMessagesOf(PdfExtractor.class, () -> {
            var page = extractor.extract(TestDocuments.pdfWithUndecodableImage(LONG_NATIVE_TEXT)).pages().getFirst();

            assertThat(page.text()).isEqualTo(LONG_NATIVE_TEXT);
        });

        assertThat(logged).contains("An embedded image could not be decoded safely; it is not OCR'd.");
        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldKeepTheNativeText_whenEmbeddedImageOcrFails() {
        when(ocr.extractText(any())).thenThrow(new IllegalStateException("engine broke"));

        var logged = loggedMessagesOf(PdfExtractor.class, () -> {
            var page = extractor.extract(TestDocuments.pdfWithEmbeddedImages(LONG_NATIVE_TEXT, 1, 0)).pages().getFirst();

            assertThat(page.text()).isEqualTo(LONG_NATIVE_TEXT);
        });

        assertThat(logged).containsExactly("Embedded-image OCR failed on one page; native text is kept.");
    }

    @Test
    void extract_shouldDoNoOcr_whenThePageHasNoRendering() {
        var capped = extractorWith(Map.of("RAG_MAX_IMAGE_DIMENSION", "100"));

        capped.extract(TestDocuments.pdf(""));
        capped.extract(TestDocuments.pdfWithEmbeddedImages(LONG_NATIVE_TEXT, 1, 0));

        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldScaleARenderingDownToTheDimensionCap_whenItFitsThePixelCap() throws IOException {
        var capped = extractorWith(Map.of("RAG_RENDER_DPI", "72", "RAG_MAX_IMAGE_DIMENSION", "500"));

        var page = capped.extract(TestDocuments.pdfOfSize(200, 1000, LONG_NATIVE_TEXT)).pages().getFirst();

        var rendering = decode(page.image());
        assertThat(rendering.getHeight()).isEqualTo(500);
        assertThat(rendering.getWidth()).isCloseTo(100, within(1));
    }

    @Test
    void extract_shouldScaleAnEmbeddedImageDownToTheDimensionCap_beforeItsOcr() throws IOException {
        var capped = extractorWith(Map.of("RAG_RENDER_DPI", "1", "RAG_MAX_IMAGE_DIMENSION", "32"));

        capped.extract(TestDocuments.pdfWithEmbeddedImages(LONG_NATIVE_TEXT, 1, 0));

        var ocrInput = ArgumentCaptor.forClass(byte[].class);
        verify(ocr).extractText(ocrInput.capture());
        var image = decode(ocrInput.getValue());
        assertThat(image.getWidth()).isEqualTo(32);
        assertThat(image.getHeight()).isEqualTo(16);
    }

    @Test
    void extract_shouldOcrImagesDrawnInsideFormsAndInlineImages_inDrawingOrder() {
        when(ocr.extractText(any())).thenReturn("form image", "inline image");

        var page = extractor.extract(TestDocuments.pdfWithFormAndInlineImages(LONG_NATIVE_TEXT)).pages().getFirst();

        assertThat(page.text()).isEqualTo("%s\n\n[embedded image text]\nform image\ninline image".formatted(LONG_NATIVE_TEXT));
    }

    @Test
    void extract_shouldReadThePage_whenAFormFieldCannotBeDrawn() {
        var logged = loggedMessagesOf(PdfPageRenderer.class, () -> {
            var page = extractor.extract(TestDocuments.formPdfWithFieldsThatCannotBeDrawn()).pages().getFirst();

            assertThat(page.text()).isEqualTo("Form text that is long enough to need no OCR.");
            assertThat(page.image()).isNotNull();
        });

        assertThat(logged).containsExactly("The form field 'nodefault' could not be drawn; the page is rendered without it.");
    }

    @Test
    void extract_shouldRenderFilledFormFields_withTheirAppearance() throws IOException {
        var page = extractor.extract(TestDocuments.filledFormPdf()).pages().getFirst();

        assertThat(darkestGray(decode(page.image()))).isZero();
    }

    @Test
    void extract_shouldRenderFilledFormFields_whoseAppearanceIsMissing() throws IOException {
        var page = extractor.extract(TestDocuments.formPdfWithoutAppearance()).pages().getFirst();

        assertThat(darkestGray(decode(page.image()))).isLessThan(64);
    }

    @Test
    void extract_shouldRenderAFilledFieldWhoseFontTheFormResourcesLack() throws IOException {
        var page = extractor.extract(TestDocuments.formPdfWithoutAppearanceOrFontResources()).pages().getFirst();

        assertThat(darkestGray(decode(page.image()))).isLessThan(64);
    }

    private static BufferedImage decode(byte[] png) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(png));
    }

    private static int darkestGray(BufferedImage image) {
        var darkest = 255;
        for (var y = 0; y < image.getHeight(); y++) {
            for (var x = 0; x < image.getWidth(); x++) {
                var rgb = image.getRGB(x, y);
                var gray = (((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF)) / 3;
                darkest = Math.min(darkest, gray);
            }
        }
        return darkest;
    }
}
