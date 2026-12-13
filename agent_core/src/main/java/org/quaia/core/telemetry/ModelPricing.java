// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import com.fasterxml.jackson.core.type.TypeReference;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.utils.JsonMappers;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * The indicative cost of model usage in USD, from the configured prices per 1,000,000 tokens keyed by the bare model id. It serves
 * oversight only (logs and the usage report); an unpriced model has no cost.
 */
public final class ModelPricing {
    private static final double TOKENS_PER_PRICE_UNIT = 1_000_000;
    private static final char PROVIDER_PREFIX_SEPARATOR = ':';
    private static final TypeReference<Map<String, ModelPrice>> PRICE_TABLE = new TypeReference<>() {
    };

    private final Map<String, ModelPrice> prices;

    /**
     * The prices of one model in USD per 1,000,000 tokens; a missing cache rate prices those tokens at the input rate.
     */
    public record ModelPrice(Double input, Double output, @Nullable Double cacheRead, @Nullable Double cacheWrite) {
        public ModelPrice {
            if (input == null || output == null) {
                throw new IllegalArgumentException("A model price needs both an input and an output rate");
            }
        }

        double cacheReadRate() {
            return cacheRead != null ? cacheRead : input;
        }

        double cacheWriteRate() {
            return cacheWrite != null ? cacheWrite : input;
        }
    }

    public ModelPricing(@NotNull Map<String, ModelPrice> prices) {
        this.prices = Map.copyOf(prices);
    }

    /**
     * Reads the price table from JSON such as {@code {"claude-haiku-5-5": {"input": 0.1, "output": 0.5, "cacheRead": 0.01}}}.
     *
     * @throws IllegalArgumentException when the JSON is not such a table
     */
    public static @NotNull ModelPricing fromJson(@NotNull String json) {
        return new ModelPricing(JsonMappers.fromJson(json, PRICE_TABLE));
    }

    /**
     * The cost of the usage of one model, which is looked up as named and then without its provider prefix (e.g. {@code anthropic:});
     * empty when the model is not priced.
     */
    public @NotNull OptionalDouble costUsd(@NotNull String modelName, int uncachedInputTokens, int cacheReadTokens,
                                           int cacheWriteTokens, int outputTokens) {
        return priceOf(modelName)
                .map(price -> OptionalDouble.of((uncachedInputTokens * price.input() + cacheReadTokens * price.cacheReadRate()
                        + cacheWriteTokens * price.cacheWriteRate() + outputTokens * price.output()) / TOKENS_PER_PRICE_UNIT))
                .orElseGet(OptionalDouble::empty);
    }

    private Optional<ModelPrice> priceOf(String modelName) {
        var price = prices.get(modelName);
        if (price != null) {
            return Optional.of(price);
        }
        return Optional.ofNullable(prices.get(modelName.substring(modelName.indexOf(PROVIDER_PREFIX_SEPARATOR) + 1)));
    }
}
