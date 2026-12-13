// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import jakarta.inject.Singleton;
import org.bytedeco.tesseract.TessBaseAPI;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.content.UnicodeWhitespace;

import java.util.concurrent.locks.ReentrantLock;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.bytedeco.leptonica.global.leptonica.pixDestroy;
import static org.bytedeco.leptonica.global.leptonica.pixReadMem;
import static org.bytedeco.tesseract.global.tesseract.OEM_LSTM_ONLY;
import static org.bytedeco.tesseract.global.tesseract.TessDeleteText;

/**
 * Offline OCR of page images on one Tesseract engine per process, created on first use from the tessdata that
 * {@code TESSDATA_PREFIX} names. Thread-safe: the engine is not, so its calls are serialized.
 */
@Singleton
final class Ocr implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(Ocr.class);

    private final String languages;
    private final ReentrantLock lock = new ReentrantLock();
    private @Nullable TessBaseAPI engine;
    private boolean initializationAttempted;

    Ocr(@NotNull RagSyncConfig config) {
        this.languages = config.getOcrLanguages();
    }

    /** Returns the recognized lines of the PNG image joined by line breaks, or an empty text when OCR is unavailable or fails. */
    @NotNull String extractText(byte @NotNull [] png) {
        lock.lock();
        try {
            var api = engine();
            return api == null ? "" : recognize(api, png);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (engine != null) {
                engine.End();
                engine.close();
                engine = null;
            }
        } finally {
            lock.unlock();
        }
    }

    private @Nullable TessBaseAPI engine() {
        if (!initializationAttempted) {
            initializationAttempted = true;
            engine = startEngine();
        }
        return engine;
    }

    private @Nullable TessBaseAPI startEngine() {
        try {
            var api = new TessBaseAPI();
            if (api.Init((String) null, languages, OEM_LSTM_ONLY) != 0) {
                api.close();
                LOG.warn("OCR is unavailable; image-only pages get no OCR text: Tesseract could not load the languages '{}'", languages);
                return null;
            }
            LOG.info("OCR engine initialized (Tesseract, languages {}).", languages);
            return api;
        } catch (LinkageError | RuntimeException e) {
            // Missing native libraries leave the sync without OCR, as an engine that cannot start does.
            LOG.warn("OCR is unavailable; image-only pages get no OCR text: {}", e.getMessage());
            return null;
        }
    }

    private static String recognize(TessBaseAPI api, byte[] png) {
        var image = pixReadMem(png, png.length);
        if (image == null) {
            LOG.warn("OCR failed on one page image; the page stays image-only: the image could not be read");
            return "";
        }
        try {
            api.SetImage(image);
            var recognized = api.GetUTF8Text();
            if (recognized == null) {
                return "";
            }
            try {
                return joinedLines(recognized.getString(UTF_8));
            } finally {
                TessDeleteText(recognized);
            }
        } catch (RuntimeException e) {
            LOG.warn("OCR failed on one page image; the page stays image-only.", e);
            return "";
        } finally {
            api.Clear();
            pixDestroy(image);
        }
    }

    private static String joinedLines(String text) {
        return UnicodeWhitespace.strip(text.lines().filter(line -> !UnicodeWhitespace.strip(line).isEmpty()).collect(joining("\n")));
    }
}
