// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelPricingTest {
    private static final ModelPricing PRICING = ModelPricing.fromJson("""
            {
              "test:priced-model": {"input": 1.0, "output": 2.0},
              "claude-opus-5": {"input": 5.0, "output": 25.0, "cacheRead": 0.5, "cacheWrite": 6.25},
              "gemini-3.5-flash": {"input": 0.3, "output": 2.5}
            }""");

    @Test
    void costUsd_shouldPriceTheTokensPerMillion() {
        assertThat(PRICING.costUsd("test:priced-model", 1_000_000, 0, 0, 1_000_000)).hasValue(3.0);
    }

    @Test
    void costUsd_shouldPriceTheCachedTokensAtTheirOwnRates_whenTheModelHasThem() {
        assertThat(PRICING.costUsd("claude-opus-5", 90, 7, 3, 10))
                .hasValue((90 * 5.0 + 7 * 0.5 + 3 * 6.25 + 10 * 25.0) / 1_000_000);
    }

    @Test
    void costUsd_shouldPriceTheCachedTokensAtTheInputRateAndFindTheModelWithoutItsProviderPrefix() {
        assertThat(PRICING.costUsd("google-gla:gemini-3.5-flash", 90, 7, 3, 10)).hasValue((100 * 0.3 + 10 * 2.5) / 1_000_000);
    }

    @Test
    void costUsd_shouldBeEmpty_whenTheModelIsNotPriced() {
        assertThat(PRICING.costUsd("unknown:model", 100, 0, 0, 100)).isEmpty();
        assertThat(ModelPricing.fromJson("{}").costUsd("claude-opus-5", 100, 0, 0, 100)).isEmpty();
    }

    @Test
    void fromJson_shouldRejectAPriceWithoutAnOutputRate() {
        assertThatThrownBy(() -> ModelPricing.fromJson("{\"claude-opus-5\": {\"input\": 5.0}}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fromJson_shouldRejectMalformedJson() {
        assertThatThrownBy(() -> ModelPricing.fromJson("claude-opus-5=5.0")).isInstanceOf(IllegalArgumentException.class);
    }
}
