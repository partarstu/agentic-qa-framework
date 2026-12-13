// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.quaia.rag.RagSyncConfig;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

/** Runs the real Tesseract engine on the tessdata the build fetched into the directory {@code TESSDATA_PREFIX} names. */
class OcrTest {
    private static Ocr ocr;

    @BeforeAll
    static void startEngine() {
        ocr = new Ocr(new RagSyncConfig(environment(Map.of())));
    }

    @AfterAll
    static void stopEngine() {
        ocr.close();
    }

    @Test
    void extractText_shouldRecognizeEachLine_andJoinThemWithLineBreaks() {
        var text = ocr.extractText(TestDocuments.imageBytes(TestDocuments.textImage("Invoice total 4711", "Paid in full"), "png"));

        assertThat(text).isEqualTo("Invoice total 4711\nPaid in full");
    }

    @Test
    void extractText_shouldGiveNothing_forAnImageWithoutText() {
        assertThat(ocr.extractText(TestDocuments.imageBytes(TestDocuments.solidImage(200, 100, Color.WHITE), "png"))).isEmpty();
    }

    @Test
    void extractText_shouldLogAndGiveNothing_whenTheImageCannotBeRead() {
        var logged = loggedMessagesOf(Ocr.class, () -> assertThat(ocr.extractText("not an image".getBytes())).isEmpty());

        assertThat(logged).containsExactly("OCR failed on one page image; the page stays image-only: the image could not be read");
    }

    @Test
    void extractText_shouldStartTheEngineOnce_andServeConcurrentCallers() throws Exception {
        try (var fresh = new Ocr(new RagSyncConfig(environment(Map.of())))) {
            var image = TestDocuments.imageBytes(TestDocuments.textImage("Concurrent"), "png");

            var logged = loggedMessagesOf(Ocr.class, () -> {
                try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    var results = IntStream.range(0, 4).mapToObj(_ -> executor.submit(() -> fresh.extractText(image))).toList();
                    for (Future<String> result : results) {
                        assertThat(result.get(60, SECONDS)).isEqualTo("Concurrent");
                    }
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });

            assertThat(logged).containsExactly("OCR engine initialized (Tesseract, languages script/Latin).");
        }
    }

    @Test
    void extractText_shouldReportOcrUnavailableOnce_andGiveNothing_whenTheLanguagesCannotBeLoaded() {
        try (var unavailable = new Ocr(new RagSyncConfig(environment(Map.of("RAG_OCR_LANGUAGES", "does-not-exist"))))) {
            var image = TestDocuments.imageBytes(TestDocuments.textImage("Hidden"), "png");

            var logged = loggedMessagesOf(Ocr.class, () -> {
                assertThat(unavailable.extractText(image)).isEmpty();
                assertThat(unavailable.extractText(image)).isEmpty();
            });

            assertThat(logged).containsExactly(
                    "OCR is unavailable; image-only pages get no OCR text: Tesseract could not load the languages 'does-not-exist'");
        }
    }

    @Test
    void close_shouldBeSafe_beforeTheEngineStarted_andAfterItStopped() {
        var started = new Ocr(new RagSyncConfig(environment(Map.of())));
        var neverStarted = new Ocr(new RagSyncConfig(environment(Map.of())));
        assertThat(started.extractText(TestDocuments.imageBytes(TestDocuments.textImage("Once"), "png"))).isEqualTo("Once");

        started.close();
        started.close();
        neverStarted.close();

        assertThat(started.extractText(TestDocuments.imageBytes(TestDocuments.textImage("Late"), "png"))).isEmpty();
    }
}
