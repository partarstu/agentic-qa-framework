// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.telemetry.GenAiMetrics;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.withEnvironment;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.MEDIUM;
import static org.quaia.core.dto.DocumentConversionCall.PAGE_IMAGES_PATH;

/**
 * A model on the Qwen route, built by the real model factory, gets the pages of an attached PDF as labelled images rendered by the
 * document conversion service, since vLLM takes no file content.
 */
@Tag("integration")
class PdfPageImagesIntegrationTest {
    private static final String KEY = "smoke-internal-key";
    private static final String COMPLETIONS = "/v1/chat/completions";
    private static final byte[] PDF = "%PDF-1.7 attached requirements".getBytes(US_ASCII);
    private static final String CHAT_COMPLETION = """
            {"id": "1", "object": "chat.completion", "created": 0, "model": "smoke-qwen",
             "choices": [{"index": 0, "message": {"role": "assistant", "content": "read"}, "finish_reason": "stop"}],
             "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}""";

    private final WireMockServer qwen = new WireMockServer(wireMockConfig().dynamicPort());
    private final DocumentConversionDouble conversion = new DocumentConversionDouble();

    @BeforeEach
    void startQwen() {
        qwen.start();
        qwen.stubFor(post(urlPathEqualTo(COMPLETIONS)).willReturn(okJson(CHAT_COMPLETION)));
    }

    @AfterEach
    void stopDoubles() {
        qwen.stop();
        conversion.close();
    }

    @Test
    void qwenRoutedModel_shouldReceiveThePagesOfAnAttachedPdfAsLabelledImages_insteadOfThePdf() throws Exception {
        var config = withEnvironment(Map.of("QWEN_ENDPOINT", "%s/v1".formatted(qwen.baseUrl()), "QWEN_API_KEY", "qwen-key",
                "DOCUMENT_CONVERSION_SERVICE_URL", conversion.baseUrl(), "INTERNAL_SERVICE_API_KEY", KEY));
        var factory = new ModelFactory(config, new BudgetManager(config), new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"));
        var model = factory.getModel("review_requirements", "qwen:smoke-qwen", new ModelSettings(MEDIUM, 1024));
        var attachment = UserMessage.from(TextContent.from("=== Attachment 1 of 1: \"spec.docx\" - start ==="),
                PdfFileContent.from(Base64.getEncoder().encodeToString(PDF), "application/pdf"),
                TextContent.from("=== Attachment 1 of 1: \"spec.docx\" - end ==="));

        var answer = model.chatModel().chat(ChatRequest.builder().messages(attachment).build());

        assertThat(answer.aiMessage().text()).isEqualTo("read");
        assertThat(conversion.bodies(PAGE_IMAGES_PATH)).singleElement().isEqualTo(PDF);
        assertThat(conversion.headerValues("X-API-Key")).containsOnly(KEY);
        var parts = userContentPartsSentToQwen();
        assertThat(parts).extracting(part -> part.path("type").asText())
                .containsExactly("text", "text", "image_url", "text", "image_url", "text");
        assertThat(parts).extracting(part -> part.path("text").asText(""))
                .containsExactly("=== Attachment 1 of 1: \"spec.docx\" - start ===", "Page 1 of 2", "", "Page 2 of 2", "",
                        "=== Attachment 1 of 1: \"spec.docx\" - end ===");
        assertThat(parts.get(2).at("/image_url/url").asText())
                .isEqualTo("data:image/png;base64,%s".formatted(Base64.getEncoder().encodeToString("smoke page 1".getBytes(US_ASCII))));
    }

    private List<JsonNode> userContentPartsSentToQwen() throws Exception {
        var requests = qwen.findAll(postRequestedFor(urlPathEqualTo(COMPLETIONS)));
        assertThat(requests).hasSize(1);
        var messages = new ObjectMapper().readTree(requests.getFirst().getBodyAsString()).path("messages");
        var user = StreamSupport.stream(messages.spliterator(), false)
                .filter(message -> message.path("role").asText().equals("user"))
                .findFirst()
                .orElseThrow();
        return StreamSupport.stream(user.path("content").spliterator(), false).toList();
    }
}
