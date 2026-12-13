// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.utils.ImageUtils.*;

class ImageUtilsTest {

    @Test
    @DisplayName("scaleImage should return scaled image")
    void scaleImage_shouldReturnScaledImage() {
        BufferedImage original = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        
        BufferedImage scaled = scaleImage(original, 0.5);
        
        assertThat(scaled.getWidth()).isEqualTo(50);
        assertThat(scaled.getHeight()).isEqualTo(50);
    }

    @Test
    @DisplayName("padImage should return padded image")
    void padImage_shouldReturnPaddedImage() {
        BufferedImage original = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        
        BufferedImage padded = padImage(original, 150, 160);
        
        assertThat(padded.getWidth()).isEqualTo(150);
        assertThat(padded.getHeight()).isEqualTo(160);
    }

    @Test
    @DisplayName("convertImageToBase64 should return base64 string")
    void convertImageToBase64_shouldReturnBase64String() {
        BufferedImage image = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        
        String base64 = convertImageToBase64(image, "png");
        
        assertThat(base64).isNotEmpty();
    }

    @Test
    @DisplayName("applyHdrCorrection should gamma encode linear RGB values")
    void applyHdrCorrection_shouldGammaEncodeLinearRgbValues() {
        BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, new Color(128, 128, 128).getRGB());

        BufferedImage corrected = applyHdrCorrection(image);
        Color correctedColor = new Color(corrected.getRGB(0, 0));

        assertThat(correctedColor.getRed()).isEqualTo(188);
        assertThat(correctedColor.getGreen()).isEqualTo(188);
        assertThat(correctedColor.getBlue()).isEqualTo(188);
    }

    @Test
    @DisplayName("applyHdrCorrection should support custom buffered image types")
    void applyHdrCorrection_shouldSupportCustomBufferedImageTypes() {
        BufferedImage image = newCustomBufferedImage();
        image.setRGB(0, 0, new Color(128, 128, 128, 255).getRGB());

        BufferedImage corrected = applyHdrCorrection(image);
        Color correctedColor = new Color(corrected.getRGB(0, 0), true);

        assertThat(corrected.getType()).isEqualTo(BufferedImage.TYPE_INT_ARGB);
        assertThat(correctedColor.getRed()).isEqualTo(188);
        assertThat(correctedColor.getGreen()).isEqualTo(188);
        assertThat(correctedColor.getBlue()).isEqualTo(188);
        assertThat(correctedColor.getAlpha()).isEqualTo(255);
    }

    private static BufferedImage newCustomBufferedImage() {
        ColorModel colorModel = ColorModel.getRGBdefault();
        return new BufferedImage(colorModel, colorModel.createCompatibleWritableRaster(1, 1), colorModel.isAlphaPremultiplied(), null);
    }

    @Test
    void toPng_shouldDropTheAlpha_andKeepTheColourOfATransparentPixel_whenTheImageFitsTheLimit() throws Exception {
        var image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0x00FF0000);
        image.setRGB(1, 0, 0xFF00FF00);

        var png = ImageIO.read(new ByteArrayInputStream(toPng(image, 2)));

        assertThat(png.getColorModel().hasAlpha()).isFalse();
        assertThat(png.getWidth()).isEqualTo(2);
        assertThat(png.getRGB(0, 0) & 0xFFFFFF).isEqualTo(0xFF0000);
        assertThat(png.getRGB(1, 0) & 0xFFFFFF).isEqualTo(0x00FF00);
    }

    @ParameterizedTest
    @CsvSource({"300, 100, 100, 100, 33", "200, 101, 100, 100, 51", "101, 200, 100, 51, 100", "1000, 1, 100, 100, 1"})
    void toPng_shouldScaleTheLongestSideDownToTheLimit_roundingTheOtherSide(int width, int height, int limit, int expectedWidth,
                                                                           int expectedHeight) throws Exception {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);

        var png = ImageIO.read(new ByteArrayInputStream(toPng(image, limit)));

        assertThat(png.getWidth()).isEqualTo(expectedWidth);
        assertThat(png.getHeight()).isEqualTo(expectedHeight);
    }

    @Test
    void toPng_shouldAverageTheAreaOfThePixelsItScalesDown() throws Exception {
        var image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 0xFFFFFF);

        var png = ImageIO.read(new ByteArrayInputStream(toPng(image, 1)));

        assertThat(png.getRGB(0, 0) & 0xFF).isBetween(126, 129);
    }

}
