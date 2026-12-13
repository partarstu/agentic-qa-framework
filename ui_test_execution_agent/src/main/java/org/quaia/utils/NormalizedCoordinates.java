// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.utils;

import org.jetbrains.annotations.NotNull;

import java.awt.Point;
import java.awt.Rectangle;
import dev.langchain4j.model.output.structured.Description;

import static java.lang.Math.min;
import static java.lang.Math.round;
import static org.quaia.utils.UiCommonUtils.getScreenSize;

/**
 * Converts between the pixels of a whole-screen screenshot, the {@code [0, 1000]} range every model reads and writes screen
 * coordinates in, and the logical screen coordinates the {@link java.awt.Robot} works in.
 */
public final class NormalizedCoordinates {
    public static final int NORMALIZED_RANGE = 1000;

    private NormalizedCoordinates() {
    }

    public static @NotNull ScreenRegion toNormalizedRegion(@NotNull Rectangle screenshotBox, int screenshotWidth,
                                                           int screenshotHeight) {
        return new ScreenRegion(normalize(screenshotBox.x, screenshotWidth), normalize(screenshotBox.y, screenshotHeight),
                normalize(screenshotBox.width, screenshotWidth), normalize(screenshotBox.height, screenshotHeight));
    }

    public static int normalize(int screenshotPixel, int screenshotExtent) {
        return (int) round((double) screenshotPixel * NORMALIZED_RANGE / screenshotExtent);
    }

    public static @NotNull Point toLogicalScreenPoint(int normalizedX, int normalizedY) {
        var screenSize = getScreenSize();
        return new Point(toLogicalPosition(normalizedX, screenSize.width), toLogicalPosition(normalizedY, screenSize.height));
    }

    public static @NotNull Point toLogicalScreenOffset(int normalizedXOffset, int normalizedYOffset) {
        var screenSize = getScreenSize();
        return new Point(toLogicalLength(normalizedXOffset, screenSize.width), toLogicalLength(normalizedYOffset, screenSize.height));
    }

    public static @NotNull Rectangle toLogicalScreenRectangle(@NotNull ScreenRegion normalizedRegion) {
        var screenSize = getScreenSize();
        return new Rectangle(toLogicalPosition(normalizedRegion.x(), screenSize.width),
                toLogicalPosition(normalizedRegion.y(), screenSize.height),
                toLogicalLength(normalizedRegion.width(), screenSize.width),
                toLogicalLength(normalizedRegion.height(), screenSize.height));
    }

    private static int toLogicalPosition(int normalizedPosition, int screenExtent) {
        // 1000 is the far edge of the screen, one pixel past the last one the pointer can reach
        return min(toLogicalLength(normalizedPosition, screenExtent), screenExtent - 1);
    }

    private static int toLogicalLength(int normalizedLength, int screenExtent) {
        return (int) round((double) normalizedLength * screenExtent / NORMALIZED_RANGE);
    }

    @Description("A rectangular region on the screen, normalized to [0, 1000] of the screen width and height.")
    public record ScreenRegion(
            @Description("The x-coordinate of the top-left corner, normalized to the screen width in [0, 1000]") int x,
            @Description("The y-coordinate of the top-left corner, normalized to the screen height in [0, 1000]") int y,
            @Description("The width of the region, normalized to the screen width in [0, 1000]") int width,
            @Description("The height of the region, normalized to the screen height in [0, 1000]") int height) {
    }
}
