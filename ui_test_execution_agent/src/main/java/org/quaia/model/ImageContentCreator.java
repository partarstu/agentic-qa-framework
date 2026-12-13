// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.model;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.ImageContent.DetailLevel;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.model.ModelFactory.ProviderRoute;

import java.awt.image.BufferedImage;

import static dev.langchain4j.data.message.ImageContent.from;
import static org.quaia.core.utils.ImageUtils.*;

/**
 * How a single agent turns a screenshot into the image its model gets, pairing the agent's detail level with the provider serving
 * it. {@code maxImagePixels} is the pixel budget a full-detail screenshot may occupy.
 */
public record ImageContentCreator(@NotNull DetailLevel detailLevel, @NotNull ProviderRoute route, int maxImagePixels) {
    private static final String DEFAULT_IMAGE_FORMAT = "png";
    private static final int PATCH_GRID = 32;
    private static final double LOW_DETAIL_BUDGET_FRACTION = 0.33;
    private static final double MEDIUM_DETAIL_BUDGET_FRACTION = 0.66;
    private static final double FULL_BUDGET_FRACTION = 1.0;
    private static final double NO_DOWNSCALING_RATIO = 1.0;

    /**
     * Sends the screenshot untouched to a model that honours the detail hint, and downscaled to its detail level to one whose
     * provider ignores the hint, since that is the only way a lower level costs less there.
     */
    @NotNull
    public ImageContent createImageContent(@NotNull BufferedImage screenshot) {
        if (route.isImageDetailSupported()) {
            return from(getImage(screenshot, DEFAULT_IMAGE_FORMAT), route.acceptedDetailLevel(detailLevel));
        } else {
            // The detail is already spent on the resolution, so the wire value must not spend it a second time
            return from(getImage(scaleForDetailLevel(screenshot), DEFAULT_IMAGE_FORMAT));
        }
    }

    /** Downscales a screenshot to the share of {@code maxImagePixels} its detail level is worth, never upscaling. */
    @NotNull
    BufferedImage scaleForDetailLevel(@NotNull BufferedImage screenshot) {
        // Sides are snapped to the PATCH_GRID the vision tower bills in, so the server's own rounding is a no-op and it processes
        // exactly the image that was sent.
        long nativePixels = (long) screenshot.getWidth() * screenshot.getHeight();
        double budget = maxImagePixels * budgetFraction(detailLevel);
        double ratio = Math.sqrt(budget / nativePixels);
        if (ratio >= NO_DOWNSCALING_RATIO) {
            return screenshot;
        }
        int targetWidth = snapToPatchGrid(screenshot.getWidth() * ratio);
        int targetHeight = snapToPatchGrid(screenshot.getHeight() * ratio);
        return scaleImage(screenshot, targetWidth, targetHeight);
    }

    /**
     * The fraction of the pixel budget a detail level may spend, where HIGH and above take all the serving stack accepts because
     * the server downscales anything more again.
     */
    private static double budgetFraction(@NotNull DetailLevel detailLevel) {
        return switch (detailLevel) {
            case LOW -> LOW_DETAIL_BUDGET_FRACTION;
            case MEDIUM -> MEDIUM_DETAIL_BUDGET_FRACTION;
            case HIGH, ULTRA_HIGH, AUTO -> FULL_BUDGET_FRACTION;
        };
    }

    /** Rounds down, so that snapping can never push the result back over the budget it was scaled to fit. */
    private static int snapToPatchGrid(double dimension) {
        return Math.max(PATCH_GRID, (int) (dimension / PATCH_GRID) * PATCH_GRID);
    }
}
