// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.conversion;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.DocumentConversionSettings;
import org.quaia.core.dto.DocumentConversionCall.MarkdownAnswer;
import org.quaia.core.dto.DocumentConversionCall.PageImagesAnswer;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;

import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static io.javalin.http.Header.CONTENT_TYPE;
import static org.quaia.core.InboundCredentialCheck.API_KEY_HEADER;
import static org.quaia.core.dto.DocumentConversionCall.FILE_NAME_PARAMETER;
import static org.quaia.core.dto.DocumentConversionCall.MARKDOWN_PATH;
import static org.quaia.core.dto.DocumentConversionCall.MAX_SHEETS_PARAMETER;
import static org.quaia.core.dto.DocumentConversionCall.PAGE_IMAGES_PATH;
import static org.quaia.core.dto.DocumentConversionCall.PDF_PATH;
import static org.quaia.core.clients.HttpCalls.formEncoded;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.core.clients.HttpCalls.sendForBytes;

/**
 * The client of the document conversion service, which converts office documents to PDF, workbooks to Markdown and PDFs to page images;
 * a call answered with 429 or 503 is repeated, and the client is thread-safe.
 */
public final class DocumentConversionClient {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentConversionClient.class);
    static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 503);
    private static final long FIRST_RETRY_DELAY_MILLIS = 1_000;
    private static final double BACKOFF_MULTIPLIER = 2;
    private static final long MAX_RETRY_DELAY_MILLIS = 16_000;
    private static final String OCTET_STREAM = "application/octet-stream";
    private static final String SERVICE_NAME = "the document conversion service";

    private final @Nullable String serviceUrl;
    private final @Nullable String apiKey;
    private final Duration timeout;
    private final int maxSheets;
    private final HttpCallPolicy callPolicy;

    public DocumentConversionClient(@NotNull AgentConfig config) {
        this(config.documentConversion(), config.getInternalServiceApiKey().orElse(null), FIRST_RETRY_DELAY_MILLIS);
    }

    DocumentConversionClient(@NotNull DocumentConversionSettings settings, @Nullable String apiKey, long firstRetryDelayMillis) {
        if (settings.maxRetries() < 0) {
            var message = "DOCUMENT_CONVERSION_SERVICE_MAX_RETRIES must not be negative, but is %d".formatted(settings.maxRetries());
            throw new IllegalArgumentException(message);
        }
        this.serviceUrl = settings.url().orElse(null);
        this.apiKey = apiKey;
        this.timeout = settings.timeout();
        this.maxSheets = settings.maxSheets();
        var retryPolicy = new RetryPolicy(settings.maxRetries(), firstRetryDelayMillis, 0, BACKOFF_MULTIPLIER, MAX_RETRY_DELAY_MILLIS, 0);
        this.callPolicy = new HttpCallPolicy(SERVICE_NAME, retryPolicy, RETRYABLE_STATUS_CODES, true);
    }

    /** Whether the service's URL is configured; without it every conversion fails. */
    public boolean isConfigured() {
        return serviceUrl != null;
    }

    /**
     * Converts an office document or presentation to PDF.
     *
     * @throws IllegalStateException if the service's URL is not configured
     * @throws HttpCallException     if the service refused the document or could not be reached
     */
    public byte @NotNull [] toPdf(byte @NotNull [] document, @NotNull String fileName) {
        var request = conversionRequest(PDF_PATH, document, fileParameters(fileName));
        return call(PDF_PATH, fileName, () -> sendForBytes(request, callPolicy).body());
    }

    /**
     * Converts the first worksheets of a workbook, at most {@code DOCUMENT_CONVERSION_MAX_SHEETS}, to one Markdown section each.
     *
     * @throws IllegalStateException if the service's URL is not configured or its answer is malformed
     * @throws HttpCallException     if the service refused the workbook or could not be reached
     */
    public @NotNull MarkdownAnswer toMarkdown(byte @NotNull [] workbook, @NotNull String fileName) {
        return toMarkdown(workbook, fileName, maxSheets);
    }

    /**
     * Converts the first worksheets of a workbook, at most the given number, to one Markdown section each.
     *
     * @throws IllegalStateException if the service's URL is not configured or its answer is malformed
     * @throws HttpCallException     if the service refused the workbook or could not be reached
     */
    public @NotNull MarkdownAnswer toMarkdown(byte @NotNull [] workbook, @NotNull String fileName, int maxSheets) {
        var parameters = new ArrayList<>(fileParameters(fileName));
        parameters.add(Map.entry(MAX_SHEETS_PARAMETER, String.valueOf(maxSheets)));
        var request = conversionRequest(MARKDOWN_PATH, workbook, parameters);
        var answer = call(MARKDOWN_PATH, fileName, () -> answerOf(send(request, callPolicy).body(), MarkdownAnswer.class));
        if (answer.sheets() == null || answer.sheets().size() > answer.totalSheetCount()
                || answer.sheets().stream().anyMatch(sheet -> sheet == null || sheet.name() == null || sheet.markdown() == null)) {
            var message = "The document conversion service answered with malformed worksheets for '%s'".formatted(fileName);
            throw new IllegalStateException(message);
        }
        return answer;
    }

    /**
     * Renders the pages of a PDF as PNG images, as many as the service renders.
     *
     * @throws IllegalStateException if the service's URL is not configured or its answer is malformed
     * @throws HttpCallException     if the service refused the PDF or could not be reached
     */
    public @NotNull PageImagesAnswer toPageImages(byte @NotNull [] pdf) {
        var request = conversionRequest(PAGE_IMAGES_PATH, pdf, List.of());
        var answer = call(PAGE_IMAGES_PATH, "PDF", () -> answerOf(send(request, callPolicy).body(), PageImagesAnswer.class));
        if (answer.pages() == null || answer.pages().size() > answer.totalPageCount()) {
            throw new IllegalStateException("The document conversion service answered with malformed page images");
        }
        return answer;
    }

    private <T> T call(String path, String documentName, Supplier<T> conversion) {
        LOG.info("Calling the document conversion service {} for '{}'...", path, documentName);
        long startNanos = System.nanoTime();
        var result = conversion.get();
        LOG.info("Document conversion {} of '{}' completed in {} ms", path, documentName,
                Duration.ofNanos(System.nanoTime() - startNanos).toMillis());
        return result;
    }

    // An answer that is no JSON of the type is a malformed answer like any other, which the callers skip.
    private static <T> T answerOf(String body, Class<T> type) {
        try {
            return readJson(body, type);
        } catch (UncheckedIOException e) {
            throw new IllegalStateException("The document conversion service answered with no valid %s".formatted(type.getSimpleName()), e);
        }
    }

    private HttpRequest conversionRequest(String path, byte[] content, List<Map.Entry<String, String>> parameters) {
        if (serviceUrl == null) {
            throw new IllegalStateException("DOCUMENT_CONVERSION_SERVICE_URL is not configured.");
        }
        var query = parameters.isEmpty() ? "" : "?%s".formatted(formEncoded(parameters));
        var request = request("%s%s%s".formatted(serviceUrl, path, query), timeout)
                .header(CONTENT_TYPE, OCTET_STREAM)
                .POST(BodyPublishers.ofByteArray(content));
        if (apiKey != null) {
            request.header(API_KEY_HEADER, apiKey);
        }
        return request.build();
    }

    private static List<Map.Entry<String, String>> fileParameters(String fileName) {
        return List.of(Map.entry(FILE_NAME_PARAMETER, fileName));
    }
}
