// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.model.anthropic.AnthropicModelCatalog;
import dev.langchain4j.model.catalog.ModelCatalog;
import dev.langchain4j.model.catalog.ModelDescription;
import dev.langchain4j.model.googleai.GoogleAiGeminiModelCatalog;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.ModelProviderSettings;
import org.quaia.core.model.ModelFactory.ProviderRoute;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

/**
 * The context windows of the models, read once per model from the provider's model catalogue (Anthropic and the Gemini API) or from
 * the configured Qwen window; a model whose window cannot be read gets a conservative fallback window. Thread-safe.
 */
final class ContextWindows {
    private static final Logger LOG = LoggerFactory.getLogger(ContextWindows.class);
    private static final Duration CATALOGUE_TIMEOUT = Duration.ofSeconds(30);
    static final int FALLBACK_CONTEXT_WINDOW = 200_000;

    private final ModelProviderSettings settings;
    private final Map<ModelKey, Integer> windows = new ConcurrentHashMap<>();

    ContextWindows(@NotNull ModelProviderSettings settings) {
        this.settings = settings;
    }

    private record ModelKey(ProviderRoute route, boolean viaVertexAi, String modelName) {
    }

    /** The window of a model, looked up on the first call so that creating a model sends no request to the provider. */
    @NotNull
    IntSupplier of(@NotNull ProviderRoute route, boolean viaVertexAi, @NotNull String modelName) {
        var key = new ModelKey(route, viaVertexAi, modelName);
        return () -> windows.computeIfAbsent(key, this::lookUp);
    }

    private int lookUp(ModelKey model) {
        var window = knownWindowOf(model);
        if (window.isEmpty()) {
            LOG.info("The context window of model '{}' is unknown, so its requests are bounded by the fallback window of {} tokens.",
                    model.modelName(), FALLBACK_CONTEXT_WINDOW);
        }
        return window.orElse(FALLBACK_CONTEXT_WINDOW);
    }

    private OptionalInt knownWindowOf(ModelKey model) {
        if (model.viaVertexAi()) {
            return OptionalInt.empty();
        }
        return switch (model.route()) {
            case QWEN_ENDPOINT -> settings.qwen().contextWindow();
            case CLAUDE -> fromCatalogue(AnthropicModelCatalog.builder()
                    .baseUrl(settings.anthropic().endpoint())
                    .apiKey(settings.anthropic().apiKey())
                    .timeout(CATALOGUE_TIMEOUT)
                    .build(), model.modelName());
            case GEMINI_API -> fromCatalogue(GoogleAiGeminiModelCatalog.builder()
                    .apiKey(settings.google().apiToken())
                    .timeout(CATALOGUE_TIMEOUT)
                    .build(), model.modelName());
            case GEMINI_VERTEX_AI, OPENAI_API, GROQ_API, HCOMPANY_ENDPOINT -> OptionalInt.empty();
        };
    }

    private static OptionalInt fromCatalogue(ModelCatalog catalogue, String modelName) {
        try {
            var window = catalogue.listModels().stream()
                    .filter(description -> modelName.equals(description.name()))
                    .map(ModelDescription::maxInputTokens)
                    .filter(Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .findFirst();
            if (window.isEmpty()) {
                LOG.warn("The model catalogue names no context window for model '{}'.", modelName);
            }
            return window;
        } catch (RuntimeException e) {
            LOG.warn("Could not read the context window of model '{}' from the model catalogue.",
                    modelName, e);
            return OptionalInt.empty();
        }
    }
}
