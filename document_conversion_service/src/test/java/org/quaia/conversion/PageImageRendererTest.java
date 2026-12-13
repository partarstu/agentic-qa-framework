// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;
import org.quaia.conversion.OfficeConverter.ConversionFailedException;
import org.quaia.conversion.OfficeConverter.ConverterBusyException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Semaphore;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

class PageImageRendererTest {
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G'};
    // The largest page a PDF allows, which at 150 DPI exceeds the pixel cap of a page image.
    private static final PDRectangle HUGE_PAGE = new PDRectangle(14_400, 14_400);

    private final PageImageRenderer renderer =
            new PageImageRenderer(new DocumentConversionConfig(environment(Map.of("CONVERSION_MAX_PAGES", "2"))));

    @Test
    void render_shouldRenderEveryPageAsAPng_upToThePageLimit_andCountEveryPage() {
        var logged = loggedMessagesOf(PageImageRenderer.class, () -> {
            var answer = renderer.render(pdf(PDRectangle.A4, PDRectangle.A4, PDRectangle.A4));

            assertThat(answer.totalPageCount()).isEqualTo(3);
            assertThat(answer.pages()).hasSize(2).allSatisfy(page -> assertThat(Arrays.copyOf(page, 4)).isEqualTo(PNG_SIGNATURE));
        });

        assertThat(logged).containsExactly("The PDF has 3 pages; only the first 2 are rendered.");
    }

    @Test
    void render_shouldGiveNoImage_forAPageBeyondThePixelCap() {
        var answer = renderer.render(pdf(HUGE_PAGE, PDRectangle.A4));

        assertThat(answer.pages()).hasSize(2);
        assertThat(answer.pages().getFirst()).isNull();
        assertThat(answer.pages().get(1)).isNotNull();
    }

    @Test
    void render_shouldFail_whenTheContentIsNoPdf() {
        assertThatThrownBy(() -> renderer.render("%PDF-1.7 but broken".getBytes(US_ASCII)))
                .isInstanceOf(ConversionFailedException.class)
                .hasMessageStartingWith("The PDF could not be opened: ");
    }

    @Test
    void render_shouldRefuseAsBusy_whenNoRenderingSlotFreesWithinTheTimeout() {
        var busyRenderer = new PageImageRenderer(new DocumentConversionConfig(environment(Map.of("CONVERSION_TIMEOUT_SECONDS", "1"))),
                new Semaphore(0));

        assertThatThrownBy(() -> busyRenderer.render(pdf(PDRectangle.A4)))
                .isInstanceOf(ConverterBusyException.class)
                .hasMessage("No conversion slot freed within 1 seconds for 'PDF'.");
    }

    @Test
    void render_shouldReleaseItsRenderingSlot_afterASuccessAndAFailure() {
        var slots = new Semaphore(1);
        var slottedRenderer = new PageImageRenderer(new DocumentConversionConfig(environment(Map.of())), slots);

        slottedRenderer.render(pdf(PDRectangle.A4));
        assertThatThrownBy(() -> slottedRenderer.render("%PDF-1.7 but broken".getBytes(US_ASCII)))
                .isInstanceOf(ConversionFailedException.class);

        assertThat(slots.availablePermits()).isEqualTo(1);
    }

    private static byte[] pdf(PDRectangle... pageSizes) {
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            for (var size : pageSizes) {
                document.addPage(new PDPage(size));
            }
            document.save(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
