// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.conversion;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.config.DocumentConversionSettings;
import org.quaia.core.dto.DocumentConversionCall.Sheet;
import org.quaia.core.clients.HttpCalls.HttpCallException;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.binaryEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serviceUnavailable;
import static com.github.tomakehurst.wiremock.client.WireMock.unauthorized;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.withEnvironment;

class DocumentConversionClientTest {
    private static final String KEY = "internal-key";
    private static final byte[] DOCUMENT = "document bytes".getBytes(US_ASCII);
    private static final String RETRIED = "retried";

    private WireMockServer service;

    @BeforeEach
    void setUp() {
        service = new WireMockServer(wireMockConfig().dynamicPort());
        service.start();
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    private DocumentConversionClient client(int maxRetries, String apiKey) {
        var settings = new DocumentConversionSettings(Optional.of(service.baseUrl()), Duration.ofSeconds(5), maxRetries, 50);
        return new DocumentConversionClient(settings, apiKey, 1);
    }

    @Test
    void toPdf_shouldPostTheDocumentWithItsFileNameAndTheApiKey_andReturnThePdf() {
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).willReturn(aResponse().withBody("%PDF-1.7".getBytes(US_ASCII))));

        var pdf = client(0, KEY).toPdf(DOCUMENT, "Requirements & notes.docx");

        assertThat(new String(pdf, US_ASCII)).isEqualTo("%PDF-1.7");
        service.verify(postRequestedFor(urlPathEqualTo("/convert/pdf"))
                .withQueryParam("fileName", equalTo("Requirements & notes.docx"))
                .withHeader("X-API-Key", equalTo(KEY))
                .withHeader("Content-Type", equalTo("application/octet-stream"))
                .withRequestBody(binaryEqualTo(DOCUMENT)));
    }

    @Test
    void toPdf_shouldSendNoApiKey_whenNoneIsConfigured() {
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).willReturn(aResponse().withBody("%PDF".getBytes(US_ASCII))));

        client(0, null).toPdf(DOCUMENT, "guide.docx");

        service.verify(postRequestedFor(urlPathEqualTo("/convert/pdf")).withHeader("X-API-Key", absent()));
    }

    @Test
    void toMarkdown_shouldAskForTheConfiguredSheetCount_andReturnTheWorksheets() {
        service.stubFor(post(urlPathEqualTo("/convert/markdown")).willReturn(okJson("""
                {"sheets": [{"name": "Limits", "markdown": "## Sheet 1: Limits"}], "totalSheetCount": 3}""")));

        var answer = client(0, KEY).toMarkdown(DOCUMENT, "limits.xlsx");

        assertThat(answer.sheets()).containsExactly(new Sheet("Limits", "## Sheet 1: Limits"));
        assertThat(answer.totalSheetCount()).isEqualTo(3);
        service.verify(postRequestedFor(urlPathEqualTo("/convert/markdown"))
                .withQueryParam("fileName", equalTo("limits.xlsx"))
                .withQueryParam("maxSheets", equalTo("50")));
    }

    @Test
    void toMarkdown_shouldAskForTheGivenSheetCount() {
        service.stubFor(post(urlPathEqualTo("/convert/markdown")).willReturn(okJson("{\"sheets\": [], \"totalSheetCount\": 0}")));

        client(0, KEY).toMarkdown(DOCUMENT, "limits.xls", 200);

        service.verify(postRequestedFor(urlPathEqualTo("/convert/markdown")).withQueryParam("maxSheets", equalTo("200")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"totalSheetCount\": 1}",
            "{\"sheets\": [{\"name\": \"A\", \"markdown\": \"a\"}, {\"name\": \"B\", \"markdown\": \"b\"}], \"totalSheetCount\": 1}",
            "{\"sheets\": [{\"name\": \"A\"}], \"totalSheetCount\": 1}",
            "{\"sheets\": [null], \"totalSheetCount\": 1}"
    })
    void toMarkdown_shouldFail_whenTheAnswerIsMalformed(String answer) {
        service.stubFor(post(urlPathEqualTo("/convert/markdown")).willReturn(okJson(answer)));

        assertThatThrownBy(() -> client(0, KEY).toMarkdown(DOCUMENT, "limits.xlsx"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The document conversion service answered with malformed worksheets for 'limits.xlsx'");
    }

    @Test
    void toPageImages_shouldPostThePdf_andReturnThePagesAndTheirCount() {
        service.stubFor(post(urlPathEqualTo("/convert/page-images")).willReturn(okJson("""
                {"pages": ["cGFnZSAx", null], "totalPageCount": 5}""")));

        var answer = client(0, KEY).toPageImages(DOCUMENT);

        assertThat(answer.pages()).hasSize(2);
        assertThat(new String(answer.pages().getFirst(), US_ASCII)).isEqualTo("page 1");
        assertThat(answer.pages().get(1)).isNull();
        assertThat(answer.totalPageCount()).isEqualTo(5);
        service.verify(postRequestedFor(urlPathEqualTo("/convert/page-images")).withRequestBody(binaryEqualTo(DOCUMENT)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"totalPageCount\": 1}", "{\"pages\": [\"cA==\", \"cA==\"], \"totalPageCount\": 1}"})
    void toPageImages_shouldFail_whenTheAnswerIsMalformed(String answer) {
        service.stubFor(post(urlPathEqualTo("/convert/page-images")).willReturn(okJson(answer)));

        assertThatThrownBy(() -> client(0, KEY).toPageImages(DOCUMENT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The document conversion service answered with malformed page images");
    }

    @Test
    void conversions_shouldFailAsAMalformedAnswer_whenTheServiceAnswersWithNoJsonOfTheType() {
        service.stubFor(post(urlPathEqualTo("/convert/markdown")).willReturn(aResponse().withBody("<html>proxy page</html>")));
        service.stubFor(post(urlPathEqualTo("/convert/page-images")).willReturn(okJson("{\"pages\": \"not a list\"}")));

        assertThatThrownBy(() -> client(0, KEY).toMarkdown(DOCUMENT, "limits.xlsx"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The document conversion service answered with no valid MarkdownAnswer")
                .hasCauseInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> client(0, KEY).toPageImages(DOCUMENT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The document conversion service answered with no valid PageImagesAnswer");
    }

    @Test
    void toPdf_shouldRepeatTheCall_whenTheServiceIsBusy() {
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).inScenario(RETRIED).whenScenarioStateIs(STARTED)
                .willReturn(serviceUnavailable()).willSetStateTo("busy once"));
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).inScenario(RETRIED).whenScenarioStateIs("busy once")
                .willReturn(aResponse().withStatus(429)).willSetStateTo("free"));
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).inScenario(RETRIED).whenScenarioStateIs("free")
                .willReturn(aResponse().withBody("%PDF".getBytes(US_ASCII))));

        var pdf = client(2, KEY).toPdf(DOCUMENT, "guide.docx");

        assertThat(new String(pdf, US_ASCII)).isEqualTo("%PDF");
        service.verify(3, postRequestedFor(urlPathEqualTo("/convert/pdf")));
    }

    @Test
    void toPdf_shouldFailWithTheStatus_whenTheServiceStaysBusy() {
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).willReturn(serviceUnavailable()));

        assertThatThrownBy(() -> client(1, KEY).toPdf(DOCUMENT, "guide.docx"))
                .isInstanceOfSatisfying(HttpCallException.class, failure -> assertThat(failure.statusCode()).hasValue(503));
        service.verify(2, postRequestedFor(urlPathEqualTo("/convert/pdf")));
    }

    @Test
    void toPdf_shouldFailWithoutRepeating_whenTheServiceRefusesTheKey() {
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).willReturn(unauthorized()));

        assertThatThrownBy(() -> client(3, KEY).toPdf(DOCUMENT, "guide.docx")).isInstanceOf(HttpCallException.class);
        service.verify(1, postRequestedFor(urlPathEqualTo("/convert/pdf")));
    }

    @Test
    void conversions_shouldFail_andCallNothing_whenTheUrlIsNotConfigured() {
        var client = new DocumentConversionClient(new DocumentConversionSettings(Optional.empty(), Duration.ofSeconds(5), 3, 50), KEY, 1);

        assertThat(client.isConfigured()).isFalse();
        assertThatThrownBy(() -> client.toPdf(DOCUMENT, "guide.docx"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("DOCUMENT_CONVERSION_SERVICE_URL is not configured.");
        assertThatThrownBy(() -> client.toMarkdown(DOCUMENT, "limits.xlsx")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client.toPageImages(DOCUMENT)).isInstanceOf(IllegalStateException.class);
        assertThat(service.getAllServeEvents()).isEmpty();
    }

    @Test
    void constructor_shouldRefuseNegativeRetries() {
        var settings = new DocumentConversionSettings(Optional.of(service.baseUrl()), Duration.ofSeconds(5), -1, 50);

        assertThatThrownBy(() -> new DocumentConversionClient(settings, KEY, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("DOCUMENT_CONVERSION_SERVICE_MAX_RETRIES must not be negative, but is -1");
    }

    @Test
    void constructor_shouldReadTheSharedSettingsAndTheInternalServiceKey() {
        var config = withEnvironment(Map.of("DOCUMENT_CONVERSION_SERVICE_URL", service.baseUrl(), "INTERNAL_SERVICE_API_KEY", KEY));
        service.stubFor(post(urlPathEqualTo("/convert/pdf")).willReturn(aResponse().withBody("%PDF".getBytes(US_ASCII))));

        var client = new DocumentConversionClient(config);
        client.toPdf(DOCUMENT, "guide.docx");

        assertThat(client.isConfigured()).isTrue();
        service.verify(postRequestedFor(urlPathEqualTo("/convert/pdf")).withHeader("X-API-Key", equalTo(KEY)));
    }
}
