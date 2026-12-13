// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.utils;

import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.utils.NormalizedCoordinates.ScreenRegion;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Comparator;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Comparator.comparingInt;
import static org.quaia.core.utils.ImageUtils.applyHdrCorrection;
import static org.quaia.core.utils.ImageUtils.toBufferedImage;
import static org.quaia.utils.NormalizedCoordinates.toLogicalScreenRectangle;

public final class UiCommonUtils {
    private static final Logger LOG = LoggerFactory.getLogger(UiCommonUtils.class);
    private static volatile boolean hdrCorrectionEnabled = false;

    private UiCommonUtils() {
    }

    private static final class RobotHolder {
        private static final Robot ROBOT = createRobot();

        private static Robot createRobot() {
            try {
                return new Robot();
            } catch (AWTException e) {
                throw new IllegalStateException("The screen robot could not be created", e);
            }
        }
    }

    public static void setHdrCorrectionEnabled(boolean enabled) {
        hdrCorrectionEnabled = enabled;
    }

    public static Object getStaticFieldValue(Field field) {
        try {
            return field.get(null);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    public static Color getColorByName(@NotNull String colorName) {
        try {
            Field colorField = Color.class.getField(colorName.toLowerCase());
            var value = getStaticFieldValue(colorField);
            checkArgument(value instanceof Color, "No suitable instance of %s found in JDK for the value of %s"
                    .formatted(Color.class.getName(), colorName));
            return (Color) value;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("No suitable instance of %s found in JDK for the value of %s"
                    .formatted(Color.class.getName(), colorName));
        }
    }

    public static String getColorName(@NotNull Color color) {
        return Arrays.stream(Color.class.getFields())
                .filter(field -> field.getType() == Color.class)
                .filter(field -> color.equals(getStaticFieldValue(field)))
                .findFirst()
                .map(Field::getName)
                .orElseThrow(() -> new IllegalStateException("No suitable color name found in JDK for the value of " + color));
    }

    public static BufferedImage captureScreen(boolean withHighestResolution) {
        Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();
        return captureScreenPart(new Rectangle(screenSize), withHighestResolution);
    }

    public static Dimension getScreenSize() {
        return Toolkit.getDefaultToolkit().getScreenSize();
    }

    public static BufferedImage captureScreen() {
        return captureScreen(true);
    }

    public static BufferedImage captureScreenPart(@NotNull Rectangle target, boolean withHighestResolution) {
        var screenShots = getRobot().createMultiResolutionScreenCapture(target);
        Comparator<BufferedImage> comparator = comparingInt(BufferedImage::getHeight);
        if (withHighestResolution) {
            comparator = comparator.reversed();
        }

        var captured = screenShots.getResolutionVariants().stream()
                .map(i -> toBufferedImage(i, target.width, target.height))
                .min(comparator)
                .orElseThrow();
        return hdrCorrectionEnabled ? applyHdrCorrection(captured) : captured;
    }

    public static Robot getRobot() {
        return RobotHolder.ROBOT;
    }

    public static Point getMouseLocation() {
        return MouseInfo.getPointerInfo().getLocation();
    }

    /** Captures the screen region normalized to {@code [0, 1000]}, or {@code null} if it is degenerate or the capture fails. */
    public static @Nullable BufferedImage captureElementScreenshot(@NotNull ScreenRegion region) {
        try {
            var logicalRect = toLogicalScreenRectangle(region);
            var screenRect = new Rectangle(getScreenSize());
            logicalRect = logicalRect.intersection(screenRect);
            if (logicalRect.width <= 0 || logicalRect.height <= 0) {
                LOG.warn("Degenerate bounding box after clamping to screen bounds: {}", logicalRect);
                return null;
            }
            return captureScreenPart(logicalRect, true);
        } catch (Exception e) {
            LOG.warn("Failed to capture element screenshot for screen region {}: {}", region, e.getMessage(), e);
            return null;
        }
    }
}