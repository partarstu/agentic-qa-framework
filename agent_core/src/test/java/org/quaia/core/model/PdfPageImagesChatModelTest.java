// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.model.PdfPageImagesChatModel.PageImageSource;
import org.quaia.core.integration.DocumentConversionDouble;

import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;
import static org.quaia.core.LoggedMessages.loggedLinesOf;
import static org.quaia.core.TestAgentConfigs.withEnvironment;

@ExtendWith(MockitoExtension.class)
class PdfPageImagesChatModelTest {
    private static final ChatResponse RESPONSE = ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
    private static final String PDF_BASE64 = Base64.getEncoder().encodeToString("%PDF-1.7 attached".getBytes(US_ASCII));
    private static final String START = "=== Attachment 1 of 1: \"spec.pdf\" - start ===";
    private static final String END = "=== Attachment 1 of 1: \"spec.pdf\" - end ===";

    private final DocumentConversionDouble conversion = new DocumentConversionDouble();
    @Mock
    private ChatModel delegate;

    @AfterEach
    void stopConversion() {
        conversion.close();
    }

    private static PageImageSource pageImagesAt(String url) {
        return new PageImageSource(new DocumentConversionClient(withEnvironment(Map.of("DOCUMENT_CONVERSION_SERVICE_URL", url,
                "DOCUMENT_CONVERSION_SERVICE_MAX_RETRIES", "0"))));
    }

    private List<Content> sentUserContents(PageImageSource pageImages, ChatMessage... messages) {
        when(delegate.chat(any(ChatRequest.class), any(ChatRequestOptions.class))).thenReturn(RESPONSE);
        var response = new PdfPageImagesChatModel(delegate, pageImages).chat(ChatRequest.builder().messages(messages).build());
        assertThat(response).isSameAs(RESPONSE);
        var sent = ArgumentCaptor.forClass(ChatRequest.class);
        verify(delegate).chat(sent.capture(), any(ChatRequestOptions.class));
        return sent.getValue().messages().stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .findFirst()
                .orElseThrow()
                .contents();
    }

    private static UserMessage withPdf() {
        return UserMessage.from(TextContent.from(START), PdfFileContent.from(PDF_BASE64, "application/pdf"), TextContent.from(END));
    }

    private static ImageContent pngOf(String text) {
        return ImageContent.from(Base64.getEncoder().encodeToString(text.getBytes(US_ASCII)), "image/png");
    }

    @Test
    void chat_shouldReplaceEveryPdfByItsLabelledPageImages_betweenTheAttachmentMarkers() {
        var contents = sentUserContents(pageImagesAt(conversion.baseUrl()), withPdf());

        assertThat(contents).containsExactly(TextContent.from(START), TextContent.from("Page 1 of 2"), pngOf("smoke page 1"),
                TextContent.from("Page 2 of 2"), pngOf("smoke page 2"), TextContent.from(END));
        assertThat(conversion.bodies("/convert/page-images")).singleElement()
                .isEqualTo(Base64.getDecoder().decode(PDF_BASE64));
    }

    @Test
    void chat_shouldSayWhichPagesAreLeftOut_andWhichPageCouldNotBeRendered() {
        try (var service = startedService()) {
            service.stubFor(post(urlPathEqualTo("/convert/page-images"))
                    .willReturn(okJson("{\"pages\": [\"cDE=\", null], \"totalPageCount\": 60}")));
            var lines = loggedLinesOf(PdfPageImagesChatModel.class, () -> assertThat(sentUserContents(pageImagesAt(service.baseUrl()),
                    withPdf())).containsExactly(TextContent.from(START), TextContent.from("Page 1 of 60"), pngOf("p1"),
                    TextContent.from("Page 2 of 60 (it could not be rendered)"), TextContent.from("Pages 3 to 60 of 60 are left out."),
                    TextContent.from(END)));

            assertThat(lines).containsExactly("ERROR A PDF has 60 pages; a model without PDF input gets only the first 2 of them.");
        }
    }

    @Test
    void chat_shouldDropThePdfWithAnError_whenTheServiceIsNotConfigured() {
        var unconfigured = new PageImageSource(new DocumentConversionClient(withEnvironment(Map.of())));
        var lines = loggedLinesOf(PdfPageImagesChatModel.class,
                () -> assertThat(sentUserContents(unconfigured, withPdf()))
                        .containsExactly(TextContent.from(START), TextContent.from(END)));

        assertThat(lines).containsExactly("ERROR A PDF is left out for a model without PDF input: its pages need the document conversion "
                + "service, whose URL (DOCUMENT_CONVERSION_SERVICE_URL) is not configured.");
    }

    @Test
    void chat_shouldDropThePdfWithAnError_whenTheServiceFails() {
        try (var service = startedService()) {
            service.stubFor(post(urlPathEqualTo("/convert/page-images")).willReturn(serverError()));
            var lines = loggedLinesOf(PdfPageImagesChatModel.class, () -> assertThat(sentUserContents(pageImagesAt(service.baseUrl()),
                    withPdf())).containsExactly(TextContent.from(START), TextContent.from(END)));

            assertThat(lines).containsExactly("ERROR A PDF is left out for a model without PDF input: rendering its pages failed.");
        }
    }

    @Test
    void chat_shouldDropAPdfGivenByItsUrlWithAnError() {
        var message = UserMessage.from(TextContent.from("Read this"), PdfFileContent.from(URI.create("https://files.example/spec.pdf")));
        var lines = loggedLinesOf(PdfPageImagesChatModel.class, () -> assertThat(sentUserContents(pageImagesAt(conversion.baseUrl()),
                message)).containsExactly(TextContent.from("Read this")));

        assertThat(lines).containsExactly(
                "ERROR A PDF given by its URL cannot be rendered as page images for a model without PDF input; it is left out.");
        assertThat(conversion.bodies("/convert/page-images")).isEmpty();
    }

    @Test
    void chat_shouldRenderTheSamePdfOnce_whenItIsSentWithEveryTurn() {
        when(delegate.chat(any(ChatRequest.class), any(ChatRequestOptions.class))).thenReturn(RESPONSE);
        var model = new PdfPageImagesChatModel(delegate, pageImagesAt(conversion.baseUrl()));

        model.chat(ChatRequest.builder().messages(withPdf()).build());
        model.chat(ChatRequest.builder().messages(withPdf(), AiMessage.from("noted"), UserMessage.from("next")).build());

        assertThat(conversion.bodies("/convert/page-images")).hasSize(1);
    }

    @Test
    void chat_shouldSendTheRequestUnchanged_whenNoUserMessageHoldsAPdf() {
        when(delegate.chat(any(ChatRequest.class), any(ChatRequestOptions.class))).thenReturn(RESPONSE);
        var request = ChatRequest.builder().messages(SystemMessage.from("You review"), UserMessage.from("No files")).build();

        new PdfPageImagesChatModel(delegate, pageImagesAt(conversion.baseUrl())).chat(request);

        verify(delegate).chat(request, ChatRequestOptions.EMPTY);
        assertThat(conversion.bodies("/convert/page-images")).isEmpty();
    }

    @Test
    void chat_shouldKeepTheOtherMessagesAndTheNameOfTheUserMessage() {
        when(delegate.chat(any(ChatRequest.class), any(ChatRequestOptions.class))).thenReturn(RESPONSE);
        var system = SystemMessage.from("You review");
        var named = UserMessage.builder().name("reviewer").contents(withPdf().contents()).build();

        var model = new PdfPageImagesChatModel(delegate, pageImagesAt(conversion.baseUrl()));

        model.chat(ChatRequest.builder().messages(system, named).build());

        var sent = ArgumentCaptor.forClass(ChatRequest.class);
        verify(delegate).chat(sent.capture(), any(ChatRequestOptions.class));
        assertThat(sent.getValue().messages().getFirst()).isSameAs(system);
        assertThat(((UserMessage) sent.getValue().messages().get(1)).name()).isEqualTo("reviewer");
    }

    @Test
    void shouldPassTheModelsParametersCapabilitiesAndProviderThrough_andCloseIt() throws Exception {
        var closeable = mock(ChatModel.class, withSettings().extraInterfaces(AutoCloseable.class));
        var parameters = ChatRequestParameters.builder().build();
        when(closeable.defaultRequestParameters()).thenReturn(parameters);
        when(closeable.supportedCapabilities()).thenReturn(Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA));
        when(closeable.provider()).thenReturn(ModelProvider.OPEN_AI);
        var model = new PdfPageImagesChatModel(closeable, pageImagesAt(conversion.baseUrl()));

        assertThat(model.defaultRequestParameters()).isSameAs(parameters);
        assertThat(model.supportedCapabilities()).containsExactly(Capability.RESPONSE_FORMAT_JSON_SCHEMA);
        assertThat(model.provider()).isEqualTo(ModelProvider.OPEN_AI);
        model.close();
        verify((AutoCloseable) closeable).close();
    }

    private static ClosableServer startedService() {
        var server = new ClosableServer();
        server.start();
        return server;
    }

    /** A WireMock server that stops when closed. */
    private static final class ClosableServer extends WireMockServer implements AutoCloseable {
        ClosableServer() {
            super(wireMockConfig().dynamicPort());
        }

        @Override
        public void close() {
            stop();
        }
    }
}
