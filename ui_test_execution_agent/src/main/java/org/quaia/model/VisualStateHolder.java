// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.model;

import org.jetbrains.annotations.NotNull;
import java.awt.image.BufferedImage;

import static java.util.Objects.requireNonNull;

/**
 * The visual state of the application as of the last screenshot taken during the current test execution.
 */
public class VisualStateHolder {
    private VisualState visualState;

    public VisualStateHolder(@NotNull VisualState visualState) {
        this.visualState = requireNonNull(visualState, "visualState");
    }

    public synchronized @NotNull VisualState get() {
        return visualState;
    }

    public synchronized void set(@NotNull VisualState visualState) {
        this.visualState = requireNonNull(visualState, "visualState");
    }

    /**
     * Represents the visual state of the application at a specific point in time.
     *
     * @param screenshot The screenshot of the application.
     */
    public record VisualState(BufferedImage screenshot) {
    }
}
