// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.jetbrains.annotations.NotNull;

import java.awt.image.BufferedImage;

/** Turns a decoded image into a stored page image: RGB, scaled down to the dimension cap keeping its aspect ratio, PNG. */
public final class ImageNormalizer {
    /** The most pixels an image may have before it is decoded, the decompression-bomb limit of common image libraries. */
    public static final long MAX_DECODED_PIXELS = 89_478_485L;

    private final int maxDimension;

    public ImageNormalizer(int maxDimension) {
        this.maxDimension = maxDimension;
    }

    /** Whether a raster of the given size fits the pixel cap that page renderings must stay within. */
    public boolean fitsRenderingCap(long width, long height) {
        return width * height <= (long) maxDimension * maxDimension;
    }

    public byte @NotNull [] toPng(@NotNull BufferedImage image) {
        return ImageUtils.toPng(image, maxDimension);
    }
}
