// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.utils.ImageNormalizer;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor.ExtractionException;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

import javax.imageio.ImageIO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

@ExtendWith(MockitoExtension.class)
class ImageExtractorTest {
    @Mock
    private Ocr ocr;

    private ImageExtractor extractor;

    @BeforeEach
    void setUp() {
        lenient().when(ocr.extractText(any())).thenReturn("");
        extractor = extractorWith(Map.of());
    }

    private ImageExtractor extractorWith(Map<String, String> environment) {
        var config = new RagSyncConfig(environment(environment));
        return new ImageExtractor(config, ocr, new ImageNormalizer(config.getMaxImageDimension()));
    }

    @Test
    void extract_shouldScaleTheImageDownToTheCap_asRgbPng_andOcrIt() throws IOException {
        when(ocr.extractText(any())).thenReturn("  German text:   Größe \n");
        var capped = extractorWith(Map.of("RAG_MAX_IMAGE_DIMENSION", "32"));

        var page = capped.extract(".jpg", TestDocuments.jpegBytes(TestDocuments.solidImage(100, 50, Color.WHITE))).pages().getFirst();

        assertThat(page.text()).isEqualTo("German text: Größe");
        var image = decode(page.image());
        assertThat(image.getWidth()).isEqualTo(32);
        assertThat(image.getHeight()).isEqualTo(16);
        assertThat(image.getColorModel().hasAlpha()).isFalse();
        assertThat(ImageIO.getImageReaders(ImageIO.createImageInputStream(new ByteArrayInputStream(page.image()))).next().getFormatName())
                .isEqualToIgnoringCase("png");
        verify(ocr).extractText(page.image());
    }

    @Test
    void extract_shouldKeepTheSize_whenTheImageFitsTheCap() throws IOException {
        var page = extractor.extract(".png", TestDocuments.imageBytes(TestDocuments.solidImage(80, 40, Color.WHITE), "png")).pages()
                .getFirst();

        var image = decode(page.image());
        assertThat(image.getWidth()).isEqualTo(80);
        assertThat(image.getHeight()).isEqualTo(40);
    }

    @Test
    void extract_shouldDropTheAlphaChannel() throws IOException {
        var transparent = new BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB);

        var page = extractor.extract(".png", TestDocuments.imageBytes(transparent, "png")).pages().getFirst();

        assertThat(decode(page.image()).getColorModel().hasAlpha()).isFalse();
    }

    @Test
    void extract_shouldKeepTheStoredColourOfTransparentPixels() throws IOException {
        var transparentWhite = new BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB);
        for (var y = 0; y < 10; y++) {
            for (var x = 0; x < 10; x++) {
                transparentWhite.setRGB(x, y, 0x00FFFFFF);
            }
        }

        var page = extractor.extract(".png", TestDocuments.imageBytes(transparentWhite, "png")).pages().getFirst();

        assertThat(decode(page.image()).getRGB(5, 5) & 0xFFFFFF).isEqualTo(0xFFFFFF);
    }

    @Test
    void extract_shouldKeepThePaletteColourOfATransparentGifIndex() throws IOException {
        var palette = new IndexColorModel(8, 2, new byte[]{(byte) 0xFF, 0}, new byte[]{(byte) 0xFF, 0}, new byte[]{(byte) 0xFF, 0}, 0);
        var transparentWhite = new BufferedImage(10, 10, BufferedImage.TYPE_BYTE_INDEXED, palette);

        var page = extractor.extract(".gif", TestDocuments.imageBytes(transparentWhite, "gif")).pages().getFirst();

        assertThat(decode(page.image()).getRGB(5, 5) & 0xFFFFFF).isEqualTo(0xFFFFFF);
    }

    @Test
    void extract_shouldTurnTheImageAsItsExifOrientationSays() throws IOException {
        var turnedClockwise = TestDocuments.jpegWithExifOrientation(TestDocuments.solidImage(80, 40, Color.WHITE), 6);

        var page = extractor.extract(".jpeg", turnedClockwise).pages().getFirst();

        var image = decode(page.image());
        assertThat(image.getWidth()).isEqualTo(40);
        assertThat(image.getHeight()).isEqualTo(80);
    }

    @Test
    void extract_shouldIngestOneTiffFramePerPage_upToTheLimit_andKeepTheTrueCount() {
        var limited = extractorWith(Map.of("RAG_MAX_PAGES_PER_DOCUMENT", "1"));

        var document = limited.extract(".tiff", TestDocuments.twoFrameImage("tiff"));

        assertThat(document.totalPageCount()).isEqualTo(2);
        assertThat(document.pages()).hasSize(1);
    }

    @Test
    void extract_shouldReadEveryTiffFrame_whenTheLimitAllows() {
        var document = extractor.extract(".tif", TestDocuments.twoFrameImage("tiff"));

        assertThat(document.totalPageCount()).isEqualTo(2);
        assertThat(document.pages()).hasSize(2).allSatisfy(page -> assertThat(page.image()).isNotNull());
    }

    @Test
    void extract_shouldReadOnlyTheFirstFrame_ofAnAnimatedGif() throws IOException {
        var document = extractor.extract(".gif", TestDocuments.twoFrameImage("gif"));

        assertThat(document.totalPageCount()).isEqualTo(1);
        assertThat(document.pages()).singleElement()
                .satisfies(page -> assertThat(decode(page.image()).getRGB(5, 5) & 0xFFFFFF).isEqualTo(0xFFFFFF));
    }

    @Test
    void extract_shouldDropADigitOnlyFirstAndLastLine_ofTheRecognizedText_asPageNumbers() {
        when(ocr.extractText(any())).thenReturn("5\nBITMAP TEXT\n12\n6\n");

        var page = extractor.extract(".bmp", TestDocuments.imageBytes(TestDocuments.solidImage(10, 10, Color.WHITE), "bmp"))
                .pages().getFirst();

        assertThat(page.text()).isEqualTo("BITMAP TEXT\n12");
    }

    @ParameterizedTest
    @CsvSource({"png, .jpg", "jpeg, .png", "png, .gif", "bmp, .webp", "png, .tiff", "gif, .bmp"})
    void extract_shouldFail_whenTheContentIsOfAnotherFormatThanTheExtension(String format, String extension) {
        var content = format.equals("jpeg") ? TestDocuments.jpegBytes(TestDocuments.solidImage(10, 10, Color.WHITE))
                : TestDocuments.imageBytes(TestDocuments.solidImage(10, 10, Color.WHITE), format);

        assertThatThrownBy(() -> extractor.extract(extension, content))
                .isInstanceOf(ExtractionException.class)
                .hasMessageStartingWith("The image could not be decoded safely: the content is ")
                .hasMessageEndingWith(", not the format of '%s'".formatted(extension));
        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldRefuseAnImageOverTheDecodingPixelLimit_beforeDecodingIt() {
        assertThatThrownBy(() -> extractor.extract(".png", TestDocuments.pngDeclaringSize(10_000, 10_000)))
                .isInstanceOf(ExtractionException.class)
                .hasMessage("""
                        The image could not be decoded safely: Image size (100000000 pixels) exceeds limit of 89478485 pixels, \
                        could be decompression bomb DOS attack.""");
        verify(ocr, never()).extractText(any());
    }

    @Test
    void extract_shouldFail_whenNoDecoderRecognizesTheContent() {
        assertThatThrownBy(() -> extractor.extract(".png", "not an image".getBytes()))
                .isInstanceOf(ExtractionException.class)
                .hasMessage("The image could not be decoded safely: no image reader recognizes the content");
    }

    @Test
    void extract_shouldFail_whenTheImageDataIsBroken() {
        var png = TestDocuments.imageBytes(TestDocuments.solidImage(30, 30, Color.WHITE), "png");
        var truncated = Arrays.copyOf(png, png.length / 2);

        assertThatThrownBy(() -> extractor.extract(".png", truncated))
                .isInstanceOf(ExtractionException.class)
                .hasMessageStartingWith("The image could not be decoded safely: ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"webp", "tiff", "jpeg", "png", "gif", "bmp"})
    void imageIo_shouldHaveAReaderForEveryIngestedRasterFormat(String format) {
        assertThat(ImageIO.getImageReadersByFormatName(format).hasNext()).isTrue();
    }

    @Test
    void extract_shouldReadATiff() {
        var document = extractor.extract(".tiff", TestDocuments.imageBytes(TestDocuments.solidImage(12, 8, Color.WHITE), "tiff"));

        assertThat(document.pages()).hasSize(1);
    }

    private static BufferedImage decode(byte[] png) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(png));
    }
}
