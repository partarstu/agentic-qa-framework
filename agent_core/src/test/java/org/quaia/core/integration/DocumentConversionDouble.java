// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.QueryParameter;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.DocumentConversionCall.MarkdownAnswer;
import org.quaia.core.dto.DocumentConversionCall.PageImagesAnswer;
import org.quaia.core.dto.DocumentConversionCall.Sheet;

import java.util.List;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.quaia.core.dto.DocumentConversionCall.FILE_NAME_PARAMETER;
import static org.quaia.core.dto.DocumentConversionCall.MARKDOWN_PATH;
import static org.quaia.core.dto.DocumentConversionCall.PAGE_IMAGES_PATH;
import static org.quaia.core.dto.DocumentConversionCall.PDF_PATH;
import static org.quaia.core.utils.JsonMappers.toJson;

/**
 * The document conversion service: it answers every document with {@link #PDF}, every workbook with the worksheets of
 * {@link #MARKDOWN} and every PDF with {@link #PAGE_IMAGES}, and records the requests.
 */
public final class DocumentConversionDouble extends WireMockDouble {
    public static final byte[] PDF = "%PDF-1.7 smoke conversion".getBytes(US_ASCII);
    public static final MarkdownAnswer MARKDOWN = new MarkdownAnswer(List.of(new Sheet("Limits", """
            ## Sheet 1: Limits

            | Row | A | B |
            |-----|---|---|
            | 1 | Product | Daily limit |
            | 2 | Card | 5000 |""")), 1);
    public static final PageImagesAnswer PAGE_IMAGES = new PageImagesAnswer(
            List.of("smoke page 1".getBytes(US_ASCII), "smoke page 2".getBytes(US_ASCII)), 2);

    public DocumentConversionDouble() {
        this(DYNAMIC_PORT);
    }

    /** Starts the double on the port, for a stack whose services reach the conversion service at a fixed address. */
    public DocumentConversionDouble(int port) {
        super(port);
        server.stubFor(post(urlPathEqualTo(PDF_PATH)).willReturn(aResponse().withHeader("Content-Type", "application/pdf").withBody(PDF)));
        server.stubFor(post(urlPathEqualTo(MARKDOWN_PATH)).willReturn(okJson(toJson(MARKDOWN))));
        server.stubFor(post(urlPathEqualTo(PAGE_IMAGES_PATH)).willReturn(okJson(toJson(PAGE_IMAGES))));
    }

    /** Answers every workbook from now on with the worksheets of the answer. */
    public void answerMarkdown(@NotNull MarkdownAnswer answer) {
        server.stubFor(post(urlPathEqualTo(MARKDOWN_PATH)).willReturn(okJson(toJson(answer))));
    }

    /** The file names sent to the route, in the order the requests arrived. */
    public @NotNull List<String> fileNames(@NotNull String path) {
        return conversions(path).stream()
                .map(request -> Optional.ofNullable(request.queryParameter(FILE_NAME_PARAMETER)).filter(QueryParameter::isPresent)
                        .map(QueryParameter::firstValue).orElse(""))
                .toList();
    }

    /** The files sent to the route, in the order the requests arrived. */
    public @NotNull List<byte[]> bodies(@NotNull String path) {
        return conversions(path).stream().map(LoggedRequest::getBody).toList();
    }

    /** The value of the header in every request, in the order they arrived; a request without it has none. */
    public @NotNull List<String> headerValues(@NotNull String header) {
        return requests(anyRequestedFor(anyUrl())).stream()
                .map(request -> request.getHeaders().getHeader(header))
                .filter(HttpHeader::isPresent)
                .map(HttpHeader::firstValue)
                .toList();
    }

    private List<LoggedRequest> conversions(String path) {
        return requests(postRequestedFor(urlPathEqualTo(path)));
    }
}
