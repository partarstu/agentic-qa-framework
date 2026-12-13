// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongHistogram;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.util.List;

import static org.quaia.core.telemetry.GenAiAttributes.AGENT_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.AGENT_OPERATION;
import static org.quaia.core.telemetry.GenAiAttributes.OPERATION_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.PROVIDER_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.REQUEST_MODEL;
import static org.quaia.core.telemetry.GenAiAttributes.TOKEN_TYPE;
import static org.quaia.core.telemetry.GenAiAttributes.TOKEN_TYPE_CACHE_CREATION;
import static org.quaia.core.telemetry.GenAiAttributes.TOKEN_TYPE_CACHE_READ;
import static org.quaia.core.telemetry.GenAiAttributes.TOKEN_TYPE_INPUT;
import static org.quaia.core.telemetry.GenAiAttributes.TOKEN_TYPE_OUTPUT;

/**
 * The GenAI client metrics of the agent: how many tokens each operation of a task spends, recorded once the task is over, and how long
 * each model call takes. Both instruments follow the OpenTelemetry GenAI semantic conventions, so a collector can aggregate them
 * together with those of other services.
 */
@Singleton
public class GenAiMetrics {
    private static final String INVOKE_AGENT_OPERATION = "invoke_agent";

    /**
     * The bucket boundaries the GenAI semantic conventions prescribe for token counts: powers of four from 1 to 2^26,
     * which keeps the resolution useful across prompts that differ by orders of magnitude.
     */
    private static final List<Long> TOKEN_BUCKET_BOUNDARIES =
            List.of(1L, 4L, 16L, 64L, 256L, 1024L, 4096L, 16384L, 65536L, 262144L, 1048576L, 4194304L, 16777216L, 67108864L);

    private final LongHistogram tokenUsage;
    private final DoubleHistogram operationDuration;

    @Inject
    public GenAiMetrics(OpenTelemetry openTelemetry, AgentConfig agentConfig) {
        this(openTelemetry, agentConfig.telemetry().meterName());
    }

    public GenAiMetrics(@NotNull OpenTelemetry openTelemetry, @NotNull String meterName) {
        var meter = openTelemetry.getMeter(meterName);
        this.tokenUsage = meter.histogramBuilder("gen_ai.client.token.usage")
                .setDescription("Tokens consumed per LLM operation and token type.")
                .setUnit("{token}")
                .ofLongs()
                .setExplicitBucketBoundariesAdvice(TOKEN_BUCKET_BOUNDARIES)
                .build();
        this.operationDuration = meter.histogramBuilder("gen_ai.client.operation.duration")
                .setDescription("Duration of a single model call.")
                .setUnit("s")
                .build();
    }

    /**
     * Records the usage of a finished task: one data point per operation, model and token type, where {@code input} counts every input
     * token and {@code cache_read} and {@code cache_creation} are the parts of it read from and written to the provider's cache.
     */
    public void recordTaskUsage(@NotNull String agentName, @NotNull List<TokenUsageRecord> usage) {
        usage.forEach(operationUsage -> {
            var attributes = Attributes.builder()
                    .put(OPERATION_NAME, INVOKE_AGENT_OPERATION)
                    .put(PROVIDER_NAME, operationUsage.providerName())
                    .put(REQUEST_MODEL, operationUsage.requestModel())
                    .put(AGENT_NAME, agentName)
                    .put(AGENT_OPERATION, operationUsage.operationName())
                    .build();
            recordTokens(attributes, TOKEN_TYPE_INPUT, operationUsage.inputTokens());
            recordTokens(attributes, TOKEN_TYPE_OUTPUT, operationUsage.outputTokens());
            recordTokens(attributes, TOKEN_TYPE_CACHE_READ, operationUsage.cachedTokens());
            recordTokens(attributes, TOKEN_TYPE_CACHE_CREATION, operationUsage.cacheWriteTokens());
        });
    }

    /**
     * Records the round-trip duration of one model call, in seconds as the convention requires.
     */
    public void recordOperationDuration(@NotNull Attributes callAttributes, long durationMillis) {
        operationDuration.record(durationMillis / 1000.0, callAttributes);
    }

    private void recordTokens(Attributes operationAttributes, String tokenType, int count) {
        tokenUsage.record(count, operationAttributes.toBuilder().put(TOKEN_TYPE, tokenType).build());
    }
}
