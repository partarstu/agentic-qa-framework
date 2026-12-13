// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.ModelProviderSettings;

import java.util.OptionalInt;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.model.ContextWindows.FALLBACK_CONTEXT_WINDOW;
import static org.quaia.core.model.ModelFactory.ProviderRoute.CLAUDE;
import static org.quaia.core.model.ModelFactory.ProviderRoute.OPENAI_API;
import static org.quaia.core.model.ModelFactory.ProviderRoute.QWEN_ENDPOINT;

class ContextWindowsTest {
    private static final String MODELS = """
            {"data": [{"type": "model", "id": "claude-haiku-5-5", "display_name": "Claude Haiku 5.5", "max_input_tokens": 200000}],
             "has_more": false}""";

    private WireMockServer wireMock;
    private AgentConfig config;
    private final ModelProviderSettings modelSettings = mock(ModelProviderSettings.class);
    private final ModelProviderSettings.Anthropic anthropicSettings = mock(ModelProviderSettings.Anthropic.class);
    private final ModelProviderSettings.Qwen qwenSettings = mock(ModelProviderSettings.Qwen.class);
    private ContextWindows contextWindows;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(options().dynamicPort());
        wireMock.start();
        config = mock(AgentConfig.class);
        lenient().when(config.models()).thenReturn(modelSettings);
        lenient().when(modelSettings.anthropic()).thenReturn(anthropicSettings);
        lenient().when(modelSettings.qwen()).thenReturn(qwenSettings);
        lenient().when(anthropicSettings.endpoint()).thenReturn(wireMock.baseUrl() + "/v1/");
        lenient().when(anthropicSettings.apiKey()).thenReturn("test-key");
        contextWindows = new ContextWindows(modelSettings);
    }

    @AfterEach
    void tearDown() {
        wireMock.stop();
    }

    @Test
    void of_shouldReadTheWindowFromTheModelCatalogueOnceAndOnlyWhenAsked() {
        wireMock.stubFor(get(urlPathEqualTo("/v1/models")).willReturn(aResponse().withHeader("Content-Type", "application/json")
                .withBody(MODELS)));

        var window = contextWindows.of(CLAUDE, false, "claude-haiku-5-5");
        wireMock.verify(0, getRequestedFor(urlPathEqualTo("/v1/models")));

        assertThat(window.getAsInt()).isEqualTo(200_000);
        assertThat(contextWindows.of(CLAUDE, false, "claude-haiku-5-5").getAsInt()).isEqualTo(200_000);
        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/v1/models")));
    }

    @Test
    void of_shouldFallBackToTheDefaultWindow_whenTheCatalogueDoesNotNameTheModel() {
        wireMock.stubFor(get(urlPathEqualTo("/v1/models")).willReturn(aResponse().withHeader("Content-Type", "application/json")
                .withBody(MODELS)));

        assertThat(contextWindows.of(CLAUDE, false, "claude-opus-5").getAsInt()).isEqualTo(FALLBACK_CONTEXT_WINDOW);
    }

    @Test
    void of_shouldFallBackToTheDefaultWindow_whenTheCatalogueCannotBeRead() {
        wireMock.stubFor(get(urlPathEqualTo("/v1/models")).willReturn(aResponse().withStatus(500)));

        assertThat(contextWindows.of(CLAUDE, false, "claude-haiku-5-5").getAsInt()).isEqualTo(FALLBACK_CONTEXT_WINDOW);
    }

    @Test
    void of_shouldTakeTheConfiguredWindow_forQwen() {
        when(qwenSettings.contextWindow()).thenReturn(OptionalInt.of(131_072));

        assertThat(contextWindows.of(QWEN_ENDPOINT, false, "qwen3-vl").getAsInt()).isEqualTo(131_072);
    }

    @Test
    void of_shouldFallBackToTheDefaultWindow_forQwen_whenNoWindowIsConfigured() {
        when(qwenSettings.contextWindow()).thenReturn(OptionalInt.empty());

        assertThat(contextWindows.of(QWEN_ENDPOINT, false, "qwen3-vl").getAsInt()).isEqualTo(200_000);
    }

    @Test
    void of_shouldFallBackToTheDefaultWindow_forAProviderWithoutACatalogueWindowOrServedByVertexAi() {
        assertThat(contextWindows.of(OPENAI_API, false, "gpt-5").getAsInt()).isEqualTo(FALLBACK_CONTEXT_WINDOW);
        assertThat(contextWindows.of(CLAUDE, true, "claude-haiku-5-5").getAsInt()).isEqualTo(FALLBACK_CONTEXT_WINDOW);
        wireMock.verify(0, getRequestedFor(urlPathEqualTo("/v1/models")));
    }
}
