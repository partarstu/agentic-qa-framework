// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.conversion.OfficeConverter.ConversionFailedException;
import org.quaia.conversion.OfficeConverter.ConverterBusyException;
import org.quaia.core.dto.DocumentConversionCall.MarkdownAnswer;
import org.quaia.core.dto.DocumentConversionCall.PageImagesAnswer;
import org.quaia.core.dto.DocumentConversionCall.Sheet;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTestClient.freePort;

class DocumentConversionServerTest {
    private static final String KEY = "internal-key";
    private static final byte[] DOCUMENT = "PK\u0003\u0004office document".getBytes(US_ASCII);
    private static final byte[] LEGACY_DOCUMENT = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1,
            1};
    private static final byte[] PDF = "%PDF-1.7 converted".getBytes(US_ASCII);

    private final OfficeConverter officeConverter = mock(OfficeConverter.class);
    private final SpreadsheetExtractor spreadsheetExtractor = mock(SpreadsheetExtractor.class);
    private final PageImageRenderer pageImageRenderer = mock(PageImageRenderer.class);
    private final HttpClient http = HttpClient.newHttpClient();
    private DocumentConversionServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() {
        var port = freePort();
        var config = new DocumentConversionConfig(environment(Map.of("PORT", String.valueOf(port), "AGENT_HOST", "localhost",
                "INTERNAL_SERVICE_API_KEY", KEY, "CONVERSION_MAX_FILE_BYTES", "64", "CONVERSION_MAX_WORKSHEETS", "5")));
        server = new DocumentConversionServer(config, officeConverter, spreadsheetExtractor, pageImageRenderer);
        server.start();
        baseUrl = "http://localhost:%d".formatted(port);
    }

    @AfterEach
    void stopServer() {
        server.close();
        http.close();
    }

    @Test
    void convertPdf_shouldAnswerWithThePdfOfTheDocument_namedByTheLastSegmentOfItsFileName() {
        when(officeConverter.toPdf(DOCUMENT, "guide.docx")).thenReturn(PDF);

        var response = post("/convert/pdf?fileName=folder%2Fguide.docx", DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type)
                .startsWith("application/pdf"));
        assertThat(response.body()).isEqualTo(PDF);
    }

    @Test
    void convertMarkdown_shouldReadAnXlsxDirectly_andAskForAtMostTheConfiguredWorksheets() {
        var answer = new MarkdownAnswer(List.of(new Sheet("Limits", "## Sheet 1: Limits")), 9);
        when(spreadsheetExtractor.extract(DOCUMENT, 5)).thenReturn(answer);

        var response = post("/convert/markdown?fileName=limits.xlsx&maxSheets=50", DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(new String(response.body(), UTF_8))
                .isEqualTo("{\"sheets\":[{\"name\":\"Limits\",\"markdown\":\"## Sheet 1: Limits\"}],\"totalSheetCount\":9}");
        verifyNoInteractions(officeConverter);
    }

    @Test
    void convertMarkdown_shouldConvertALegacyWorkbookToXlsxFirst_andTakeTheRequestedSheetCount() {
        var xlsx = "converted workbook".getBytes(US_ASCII);
        when(officeConverter.toXlsx(LEGACY_DOCUMENT, "legacy.xls")).thenReturn(xlsx);
        when(spreadsheetExtractor.extract(xlsx, 2)).thenReturn(new MarkdownAnswer(List.of(), 0));

        var response = post("/convert/markdown?fileName=legacy.xls&maxSheets=2", LEGACY_DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        verify(spreadsheetExtractor).extract(xlsx, 2);
    }

    @Test
    void convertMarkdown_shouldConvertTheConfiguredWorksheets_whenTheCallerAsksForNoCount() {
        when(spreadsheetExtractor.extract(any(), anyInt())).thenReturn(new MarkdownAnswer(List.of(), 0));

        post("/convert/markdown?fileName=book.ods", DOCUMENT, KEY);

        verify(spreadsheetExtractor).extract(any(), eq(5));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/convert/pdf|legacy.doc|PK\u0003\u0004 an archive|The content of 'legacy.doc' is no '.doc' file.",
            "/convert/pdf|deck.ppt|random bytes of no format|The content of 'deck.ppt' is no '.ppt' file.",
            "/convert/pdf|guide.docx|{\\rtf1 rich text|The content of 'guide.docx' is no '.docx' file.",
            "/convert/pdf|memo.rtf|PK\u0003\u0004 an archive|The content of 'memo.rtf' is no '.rtf' file.",
            "/convert/pdf|policy.odt|plain text|The content of 'policy.odt' is no '.odt' file.",
            "/convert/markdown|book.xls|PK\u0003\u0004 an archive|The content of 'book.xls' is no '.xls' file.",
            "/convert/markdown|book.xlsx|%PDF-1.7|The content of 'book.xlsx' is no '.xlsx' file."
    })
    void conversions_shouldRefuseAFileWhoseContentIsNotOfItsFormat_withoutConvertingIt(String path, String fileName, String content,
                                                                                         String detail) {
        var response = post("%s?fileName=%s".formatted(path, fileName), content.getBytes(US_ASCII), KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"detail\":\"%s\"}".formatted(detail));
        verifyNoInteractions(officeConverter, spreadsheetExtractor);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "memo.rtf|{\\rtf1 rich text", "legacy.doc|", "slides.odp|PK\u0003\u0004 an archive", "guide.docx|PK\u0003\u0004 an archive"
    })
    void convertPdf_shouldConvertAFileWhoseContentIsOfItsFormat(String fileName, String content) {
        var body = content == null ? LEGACY_DOCUMENT : content.getBytes(US_ASCII);
        when(officeConverter.toPdf(body, fileName)).thenReturn(PDF);

        var response = post("/convert/pdf?fileName=%s".formatted(fileName), body, KEY);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"/convert/pdf|guide.docx", "/convert/pdf|deck.pptx", "/convert/markdown|book.xlsx"})
    void conversions_shouldRefuseALegacyOrEncryptedOle2File_underAnOoxmlExtension(String path, String fileName) {
        var response = post("%s?fileName=%s".formatted(path, fileName), LEGACY_DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"detail\":\"The content of '%s' is no '%s' file.\"}"
                .formatted(fileName, fileName.substring(fileName.lastIndexOf('.'))));
        verifyNoInteractions(officeConverter, spreadsheetExtractor);
    }

    @Test
    void convertPageImages_shouldAnswerWithThePagesOfThePdf() {
        when(pageImageRenderer.render(PDF)).thenReturn(new PageImagesAnswer(Arrays.asList("p1".getBytes(US_ASCII), null), 7));

        var response = post("/convert/page-images", PDF, KEY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"pages\":[\"cDE=\",null],\"totalPageCount\":7}");
    }

    @Test
    void convertPageImages_shouldRefuseABodyThatIsNoPdf() {
        var response = post("/convert/page-images", DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(415);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"detail\":\"The request body is no PDF.\"}");
        verifyNoInteractions(pageImageRenderer);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {"none", "wrong-key"})
    void conversions_shouldRefuseARequestWithoutTheInternalServiceKey(String key) {
        var responses = List.of(post("/convert/pdf?fileName=a.docx", DOCUMENT, key),
                post("/convert/markdown?fileName=a.xlsx", DOCUMENT, key), post("/convert/page-images", PDF, key));

        assertThat(responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(401));
        verifyNoInteractions(officeConverter, spreadsheetExtractor, pageImageRenderer);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/convert/pdf|415|Files of type '.xlsx' are not converted by this route.|fileName=book.xlsx",
            "/convert/pdf|415|Files of type '.pdf' are not converted by this route.|fileName=guide.pdf",
            "/convert/markdown|415|Files of type '.docx' are not converted by this route.|fileName=guide.docx",
            "/convert/pdf|422|The query parameter 'fileName' is required.|other=1",
            "/convert/pdf|422|The query parameter 'fileName' is required.|fileName=%20",
            "/convert/markdown|422|The query parameter 'maxSheets' must be a positive integer.|fileName=a.xlsx&maxSheets=0",
            "/convert/markdown|422|The query parameter 'maxSheets' must be a positive integer.|fileName=a.xlsx&maxSheets=many"
    })
    void conversions_shouldRefuseAnInvalidRequest_withItsReason(String path, int status, String detail, String query) {
        var response = post("%s?%s".formatted(path, query), DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"detail\":\"%s\"}".formatted(detail));
        verifyNoInteractions(officeConverter, spreadsheetExtractor);
    }

    @Test
    void conversions_shouldRefuseAnEmptyBody() {
        var response = post("/convert/pdf?fileName=a.docx", new byte[0], KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"detail\":\"The request body holds no file.\"}");
    }

    @Test
    void conversions_shouldRefuseAFileOverTheSizeLimit() {
        var response = post("/convert/pdf?fileName=a.docx", new byte[65], KEY);

        assertThat(response.statusCode()).isEqualTo(413);
        verifyNoInteractions(officeConverter);
    }

    @Test
    void conversions_shouldAnswer422WithTheReason_whenTheDocumentCannotBeConverted() {
        when(officeConverter.toPdf(any(), anyString())).thenThrow(new ConversionFailedException("soffice exited with 1: broken"));

        var response = post("/convert/pdf?fileName=a.docx", DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"detail\":\"soffice exited with 1: broken\"}");
    }

    @Test
    void conversions_shouldAnswer503_whenEveryConversionSlotStaysTaken() {
        when(officeConverter.toPdf(any(), anyString())).thenThrow(new ConverterBusyException("No conversion slot freed."));

        var response = post("/convert/pdf?fileName=a.docx", DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(503);
    }

    @Test
    void conversions_shouldAnswer500WithoutDetails_whenTheConversionFailsUnexpectedly() {
        when(officeConverter.toPdf(any(), anyString())).thenThrow(new UncheckedIOException(new IOException("disk full")));

        var response = post("/convert/pdf?fileName=a.docx", DOCUMENT, KEY);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(new String(response.body(), UTF_8)).isEqualTo("{\"detail\":\"Internal Server Error\"}");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ready_shouldAnswerWhetherLibreOfficeIsInstalled_withoutAKey(boolean isAvailable) {
        when(officeConverter.isAvailable()).thenReturn(isAvailable);

        var response = get("/ready");

        assertThat(response.statusCode()).isEqualTo(isAvailable ? 200 : 503);
        assertThat(response.body()).isEqualTo(isAvailable ? "{\"status\":\"ready\"}" : "{\"detail\":\"LibreOffice is not installed\"}");
    }

    @Test
    void health_shouldAnswerWithoutAKey() {
        assertThat(get("/health").statusCode()).isEqualTo(200);
    }

    private HttpResponse<byte[]> post(String pathAndQuery, byte[] body, String key) {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery)).POST(BodyPublishers.ofByteArray(body));
        if (key != null) {
            request.header("X-API-Key", key);
        }
        return send(request.build(), BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> get(String path) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(), BodyHandlers.ofString());
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        try {
            return http.send(request, handler);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
