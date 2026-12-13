// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.telemetry.GenAiAttributes.SERVER_ADDRESS;

class TokenUsageRecordTest {

    private static final TokenUsageRecord RECORD =
            new TokenUsageRecord("execute_test_step", "openai", "gpt-test", "gpt-test", "gpt-test-0815", "api.example.org", 1, 10, 20,
                    5, 2, 3, 1500);

    @Test
    void plus_shouldAddTheCountsAndKeepTheAttributesOfTheReceiver() {
        var other = new TokenUsageRecord("execute_test_step", "openai", "gpt-test", "gpt-test", "gpt-test-0816", null, 2, 1, 2, 3, 4, 5,
                500);

        var sum = RECORD.plus(other);

        assertThat(sum.requests()).isEqualTo(3);
        assertThat(sum.inputTokens()).isEqualTo(11);
        assertThat(sum.outputTokens()).isEqualTo(22);
        assertThat(sum.cachedTokens()).isEqualTo(8);
        assertThat(sum.cacheWriteTokens()).isEqualTo(6);
        assertThat(sum.toolCalls()).isEqualTo(8);
        assertThat(sum.durationMillis()).isEqualTo(2000);
        assertThat(sum.responseModel()).isEqualTo("gpt-test-0815");
        assertThat(sum.serverAddress()).isEqualTo("api.example.org");
    }

    @Test
    void totalTokens_shouldAddTheOutputToTheInputWhichAlreadyHoldsTheCachedTokens() {
        assertThat(RECORD.totalTokens()).isEqualTo(30);
    }

    @Test
    void uncachedInputTokens_shouldLeaveOutTheCacheReadAndWriteTokens() {
        assertThat(RECORD.uncachedInputTokens()).isEqualTo(3);
    }

    @Test
    void uncachedInputTokens_shouldNotGoBelowZero_whenTheProviderReportsMoreCachedThanInputTokens() {
        var record = new TokenUsageRecord("main", "anthropic", "claude", "claude", "claude", null, 1, 5, 0, 4, 3, 0, 0);

        assertThat(record.uncachedInputTokens()).isZero();
    }

    @Test
    void toAttributes_shouldOmitTheServerAddress_whenThereIsNone() {
        var withoutAddress = new TokenUsageRecord("execute_test_step", "gcp.gen_ai", "gemini", "gemini", "gemini", null, 1, 1, 2, 0, 0,
                0, 10);

        assertThat(RECORD.toAttributes().get(SERVER_ADDRESS)).isEqualTo("api.example.org");
        assertThat(withoutAddress.toAttributes().get(SERVER_ADDRESS)).isNull();
    }

    @Test
    void toLogLine_shouldStateTheOperationAndTheCounts() {
        assertThat(RECORD.toLogLine())
                .isEqualTo("operation = execute_test_step, provider = openai, model = gpt-test-0815, requests = 1, input tokens = 10, " +
                        "output tokens = 20, cached tokens = 5, cache write tokens = 2, total tokens = 30, tool calls = 3, " +
                        "duration = 1500 ms");
    }
}
