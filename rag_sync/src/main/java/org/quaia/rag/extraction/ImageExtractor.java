// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.utils.ImageNormalizer;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedText;
import org.quaia.rag.extraction.DocumentExtractor.ExtractionException;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

import javax.imageio.IIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;

import static com.twelvemonkeys.contrib.exif.EXIFUtilities.findImageOrientation;
import static com.twelvemonkeys.contrib.tiff.TIFFUtilities.applyOrientation;
import static org.quaia.core.utils.ImageNormalizer.MAX_DECODED_PIXELS;

/**
 * Reads a raster image as one page per frame, or only its first frame when it is an animation: the frame normalized as the page image,
 * its OCR text as the page text.
 */
@Singleton
final class ImageExtractor {
    private static final Set<String> ANIMATION_SUFFIXES = Set.of("gif", "webp");

    private final int maxPages;
    private final Ocr ocr;
    private final ImageNormalizer normalizer;

    ImageExtractor(@NotNull RagSyncConfig config, @NotNull Ocr ocr, @NotNull ImageNormalizer normalizer) {
        this.maxPages = config.getMaxPagesPerDocument();
        this.ocr = ocr;
        this.normalizer = normalizer;
    }

    /**
     * Reads the frames of the image.
     *
     * @param extension the lower-case extension of the file name with its dot, which must name the format of the content
     * @throws ExtractionException when the content is no image of that format or cannot be decoded safely
     */
    @NotNull ExtractedDocument extract(@NotNull String extension, byte @NotNull [] content) {
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(content))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IIOException("no image reader recognizes the content");
            }
            var reader = readers.next();
            var suffix = extension.substring(1);
            try {
                requireFormatOf(reader, suffix);
                reader.setInput(input);
                return readFrames(reader, ANIMATION_SUFFIXES.contains(suffix));
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            // Image decoders signal malformed input with unchecked exceptions too; either way the file is not ingested.
            throw new ExtractionException("The image could not be decoded safely: %s".formatted(e.getMessage()), e);
        }
    }

    private ExtractedDocument readFrames(ImageReader reader, boolean isAnimation) throws IOException {
        var totalPageCount = isAnimation ? 1 : reader.getNumImages(true);
        var pages = new ArrayList<PageContent>();
        for (var index = 0; index < Math.min(totalPageCount, maxPages); index++) {
            requireDecodableSize(reader.getWidth(index), reader.getHeight(index));
            var frame = applyOrientation(reader.read(index), findImageOrientation(reader.getImageMetadata(index)).value());
            var png = normalizer.toPng(frame);
            pages.add(new PageContent(ExtractedText.normalizePage(ocr.extractText(png)), png));
        }
        return new ExtractedDocument(pages, totalPageCount);
    }

    private static void requireFormatOf(ImageReader reader, String suffix) throws IOException {
        var suffixes = Arrays.stream(reader.getOriginatingProvider().getFileSuffixes()).map(name -> name.toLowerCase(Locale.ROOT));
        if (suffixes.noneMatch(suffix::equals)) {
            throw new IIOException("the content is %s, not the format of '.%s'".formatted(reader.getFormatName(), suffix));
        }
    }

    private static void requireDecodableSize(long width, long height) throws IIOException {
        var pixels = width * height;
        if (pixels > MAX_DECODED_PIXELS) {
            throw new IIOException("Image size (%d pixels) exceeds limit of %d pixels, could be decompression bomb DOS attack."
                    .formatted(pixels, MAX_DECODED_PIXELS));
        }
    }
}
