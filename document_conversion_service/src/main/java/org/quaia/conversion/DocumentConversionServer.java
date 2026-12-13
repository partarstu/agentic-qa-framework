// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.apache.poi.poifs.filesystem.FileMagic;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.conversion.OfficeConverter.ConversionFailedException;
import org.quaia.conversion.OfficeConverter.ConverterBusyException;
import org.quaia.core.AbstractServer;
import org.quaia.core.InboundCredentialCheck;
import org.quaia.core.JavalinAppFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.clients.conversion.OfficeFormat;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.javalin.http.HttpStatus.CONTENT_TOO_LARGE;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static io.javalin.http.HttpStatus.UNPROCESSABLE_CONTENT;
import static io.javalin.http.HttpStatus.UNSUPPORTED_MEDIA_TYPE;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.apache.poi.poifs.filesystem.FileMagic.BIFF2;
import static org.apache.poi.poifs.filesystem.FileMagic.BIFF3;
import static org.apache.poi.poifs.filesystem.FileMagic.BIFF4;
import static org.apache.poi.poifs.filesystem.FileMagic.OLE2;
import static org.apache.poi.poifs.filesystem.FileMagic.OOXML;
import static org.apache.poi.poifs.filesystem.FileMagic.RTF;
import static org.quaia.core.InboundCredentialCheck.internalServiceKey;
import static org.quaia.core.JavalinAppFactory.guarded;
import static org.quaia.core.JavalinAppFactory.serveHealth;
import static org.quaia.core.dto.DocumentConversionCall.FILE_NAME_PARAMETER;
import static org.quaia.core.dto.DocumentConversionCall.MARKDOWN_PATH;
import static org.quaia.core.dto.DocumentConversionCall.MAX_SHEETS_PARAMETER;
import static org.quaia.core.dto.DocumentConversionCall.PAGE_IMAGES_PATH;
import static org.quaia.core.dto.DocumentConversionCall.PDF_PATH;

/**
 * The document conversion service's main class: behind the internal-service key it converts office documents to PDF, workbooks to
 * Markdown and PDFs to page images, and it answers the liveness and readiness checks.
 */
@Singleton
public final class DocumentConversionServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentConversionServer.class);
    private static final String READY_PATH = "/ready";
    private static final String PDF_MEDIA_TYPE = "application/pdf";
    private static final String XLSX_EXTENSION = ".xlsx";
    private static final byte[] PDF_SIGNATURE = "%PDF-".getBytes(US_ASCII);
    private static final String NOT_READY_DETAIL = "LibreOffice is not installed";
    private static final String CONVERSION_FAILURE = "The document conversion failed";
    // LibreOffice imports content it cannot recognize as plain text, and converts a legacy file renamed to an OOXML extension, so a
    // file is converted only when its signature is of its format: the legacy binary formats are OLE2 containers, OOXML and OpenDocument
    // ZIP archives. An encrypted OOXML file, an OLE2 container, is refused too, as LibreOffice could not open it without its password.
    private static final Map<String, Set<FileMagic>> SIGNATURES_BY_EXTENSION = Map.ofEntries(
            Map.entry(".doc", Set.of(OLE2)), Map.entry(".ppt", Set.of(OLE2)), Map.entry(".xls", Set.of(OLE2, BIFF2, BIFF3, BIFF4)),
            Map.entry(".docx", Set.of(OOXML)), Map.entry(".pptx", Set.of(OOXML)), Map.entry(".xlsx", Set.of(OOXML)),
            Map.entry(".odt", Set.of(OOXML)), Map.entry(".odp", Set.of(OOXML)), Map.entry(".ods", Set.of(OOXML)),
            Map.entry(".rtf", Set.of(RTF)));

    private final DocumentConversionConfig config;
    private final OfficeConverter officeConverter;
    private final SpreadsheetExtractor spreadsheetExtractor;
    private final PageImageRenderer pageImageRenderer;
    private final InboundCredentialCheck apiKeyCheck;
    // Set once by start(); close() runs on the JVM's shutdown hook thread.
    private volatile @Nullable Javalin app;

    @Inject
    DocumentConversionServer(@NotNull DocumentConversionConfig config, @NotNull OfficeConverter officeConverter,
                             @NotNull SpreadsheetExtractor spreadsheetExtractor, @NotNull PageImageRenderer pageImageRenderer) {
        this.config = config;
        this.officeConverter = officeConverter;
        this.spreadsheetExtractor = spreadsheetExtractor;
        this.pageImageRenderer = pageImageRenderer;
        this.apiKeyCheck = internalServiceKey(config, null);
    }

    private record Readiness(@NotNull String status) {
    }

    static void main() {
        AbstractServer.launch().get(DocumentConversionServer.class).start();
    }

    /** Serves on the configured host and port. */
    public @NotNull Javalin start() {
        var started = JavalinAppFactory.create(this::configure).start(config.getHost(), config.getStartPort());
        app = started;
        LOG.info("Document conversion service started on {}:{}", config.getHost(), started.port());
        return started;
    }

    @Override
    public void close() {
        var started = app;
        if (started != null) {
            started.stop();
        }
    }

    private void configure(JavalinConfig javalin) {
        javalin.http.maxRequestSize = config.getMaxFileBytes();
        serveHealth(javalin);
        javalin.routes.get(READY_PATH, this::ready);
        List.of(PDF_PATH, MARKDOWN_PATH, PAGE_IMAGES_PATH).forEach(path -> javalin.routes.before(path, apiKeyCheck));
        javalin.routes.post(PDF_PATH, guarded(this::toPdf, LOG, CONVERSION_FAILURE));
        javalin.routes.post(MARKDOWN_PATH, guarded(this::toMarkdown, LOG, CONVERSION_FAILURE));
        javalin.routes.post(PAGE_IMAGES_PATH, guarded(this::toPageImages, LOG, CONVERSION_FAILURE));
    }

    private void ready(Context context) {
        if (!officeConverter.isAvailable()) {
            throw new HttpFailure(SERVICE_UNAVAILABLE, NOT_READY_DETAIL);
        }
        context.json(new Readiness("ready"));
    }

    private void toPdf(Context context) {
        var fileName = officeFileName(context, OfficeFormat.DOCUMENT);
        var content = officeBody(context, fileName);
        var pdf = converted(fileName, content.length, () -> officeConverter.toPdf(content, fileName),
                converted -> "a PDF of %d bytes".formatted(converted.length));
        context.contentType(PDF_MEDIA_TYPE).result(pdf);
    }

    private void toMarkdown(Context context) {
        var fileName = officeFileName(context, OfficeFormat.SPREADSHEET);
        var maxSheets = Math.min(maxSheets(context), config.getMaxWorksheets());
        var content = officeBody(context, fileName);
        var answer = converted(fileName, content.length, () -> spreadsheetExtractor.extract(asXlsx(content, fileName), maxSheets),
                converted -> "%d of %d worksheet(s) as Markdown".formatted(Objects.requireNonNull(converted.sheets()).size(),
                        converted.totalSheetCount()));
        context.json(answer);
    }

    private void toPageImages(Context context) {
        var content = body(context);
        if (!Arrays.equals(content, 0, Math.min(PDF_SIGNATURE.length, content.length), PDF_SIGNATURE, 0, PDF_SIGNATURE.length)) {
            throw new HttpFailure(UNSUPPORTED_MEDIA_TYPE, "The request body is no PDF.");
        }
        var answer = converted("PDF", content.length, () -> pageImageRenderer.render(content),
                rendered -> "%d of %d page image(s)".formatted(Objects.requireNonNull(rendered.pages()).size(), rendered.totalPageCount()));
        context.json(answer);
    }

    // LibreOffice reads an XLS or ODS workbook into XLSX, whose stored cell values the extractor reads.
    private byte[] asXlsx(byte[] content, String fileName) {
        return OfficeFormat.extensionOf(fileName).equals(XLSX_EXTENSION) ? content : officeConverter.toXlsx(content, fileName);
    }

    private static String officeFileName(Context context, OfficeFormat expectedFormat) {
        var fileName = context.queryParam(FILE_NAME_PARAMETER);
        if (fileName == null || fileName.isBlank()) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, "The query parameter '%s' is required.".formatted(FILE_NAME_PARAMETER));
        }
        if (OfficeFormat.of(fileName).filter(format -> format == expectedFormat).isEmpty()) {
            var message = "Files of type '%s' are not converted by this route.".formatted(OfficeFormat.extensionOf(fileName));
            throw new HttpFailure(UNSUPPORTED_MEDIA_TYPE, message);
        }
        return OfficeFormat.lastPathSegment(fileName);
    }

    private byte[] officeBody(Context context, String fileName) {
        var content = body(context);
        var extension = OfficeFormat.extensionOf(fileName);
        if (!SIGNATURES_BY_EXTENSION.get(extension).contains(FileMagic.valueOf(content))) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, "The content of '%s' is no '%s' file.".formatted(fileName, extension));
        }
        return content;
    }

    private static int maxSheets(Context context) {
        var value = context.queryParam(MAX_SHEETS_PARAMETER);
        if (value == null) {
            return Integer.MAX_VALUE;
        }
        try {
            var maxSheets = Integer.parseInt(value.strip());
            if (maxSheets >= 1) {
                return maxSheets;
            }
        } catch (NumberFormatException _) {
            // Answered below like any other value that is no positive number.
        }
        var message = "The query parameter '%s' must be a positive integer.".formatted(MAX_SHEETS_PARAMETER);
        throw new HttpFailure(UNPROCESSABLE_CONTENT, message);
    }

    private byte[] body(Context context) {
        var content = context.bodyAsBytes();
        if (content.length > config.getMaxFileBytes()) {
            throw new HttpFailure(CONTENT_TOO_LARGE, "The file exceeds %d bytes.".formatted(config.getMaxFileBytes()));
        }
        if (content.length == 0) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, "The request body holds no file.");
        }
        return content;
    }

    private static <T> T converted(String fileName, int size, Supplier<T> conversion, Function<T, String> outcome) {
        long startNanos = System.nanoTime();
        try {
            var result = conversion.get();
            LOG.info("Converted '{}' ({} bytes) to {} in {} ms", fileName, size, outcome.apply(result), elapsedMillis(startNanos));
            return result;
        } catch (ConversionFailedException e) {
            LOG.warn("Converting '{}' ({} bytes) failed after {} ms: {}", fileName, size, elapsedMillis(startNanos), e.getMessage());
            throw new HttpFailure(UNPROCESSABLE_CONTENT, e.getMessage(), e);
        } catch (ConverterBusyException e) {
            LOG.warn("Converting '{}' ({} bytes) was refused: {}", fileName, size, e.getMessage());
            throw new HttpFailure(SERVICE_UNAVAILABLE, e.getMessage(), e);
        }
    }

    private static long elapsedMillis(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }
}
