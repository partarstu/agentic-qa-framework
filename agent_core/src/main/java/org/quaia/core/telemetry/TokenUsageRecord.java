// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import io.opentelemetry.api.common.Attributes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static org.quaia.core.telemetry.GenAiAttributes.OPERATION_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.PROVIDER_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.REQUEST_MODEL;
import static org.quaia.core.telemetry.GenAiAttributes.RESPONSE_MODEL;
import static org.quaia.core.telemetry.GenAiAttributes.SERVER_ADDRESS;

/**
 * What one model call - or, once accumulated, all calls of one sub-agent operation and model - cost. The same record feeds the
 * per-call debug log line, the metrics, the token budget and the usage artifact of the finished task, so all of them describe the
 * usage with the same names.
 *
 * @param requestModel     the model id sent to the provider
 * @param configuredModel  the model as the agent configured it, with its provider prefix where it has one (e.g.
 *                         {@code anthropic:claude-haiku-5-5}), under which the usage is reported and priced
 * @param inputTokens      every input token of the requests, the ones read from or written to the provider's cache included
 * @param cachedTokens     the input tokens read from the provider's cache
 * @param cacheWriteTokens the input tokens written to the provider's cache
 * @param toolCalls        the tool calls the model asked for in its responses
 */
public record TokenUsageRecord(@NotNull String operationName, @NotNull String providerName, @NotNull String requestModel,
                               @NotNull String configuredModel, @NotNull String responseModel, @Nullable String serverAddress,
                               int requests, int inputTokens, int outputTokens, int cachedTokens, int cacheWriteTokens, int toolCalls,
                               long durationMillis) {

    public int totalTokens() {
        return inputTokens + outputTokens;
    }

    /** The input tokens neither read from nor written to the provider's cache, which are priced at the plain input rate. */
    public int uncachedInputTokens() {
        return Math.max(0, inputTokens - cachedTokens - cacheWriteTokens);
    }

    /**
     * The attributes shared by both instruments, without the task id, whose unbounded values would explode the metric
     * cardinality.
     */
    public Attributes toAttributes() {
        var builder = Attributes.builder()
                .put(OPERATION_NAME, operationName)
                .put(PROVIDER_NAME, providerName)
                .put(REQUEST_MODEL, requestModel)
                .put(RESPONSE_MODEL, responseModel);
        if (serverAddress != null && !serverAddress.isBlank()) {
            builder.put(SERVER_ADDRESS, serverAddress);
        }
        return builder.build();
    }

    /** Adds the counts of another call of the same operation, keeping the receiver's operation, provider and model attributes. */
    public TokenUsageRecord plus(@NotNull TokenUsageRecord other) {
        return new TokenUsageRecord(operationName, providerName, requestModel, configuredModel, responseModel, serverAddress,
                requests + other.requests, inputTokens + other.inputTokens, outputTokens + other.outputTokens,
                cachedTokens + other.cachedTokens, cacheWriteTokens + other.cacheWriteTokens, toolCalls + other.toolCalls,
                durationMillis + other.durationMillis);
    }

    public String toLogLine() {
        return ("operation = %s, provider = %s, model = %s, requests = %d, input tokens = %d, output tokens = %d, cached tokens = %d, " +
                "cache write tokens = %d, total tokens = %d, tool calls = %d, duration = %d ms")
                .formatted(operationName, providerName, responseModel, requests, inputTokens, outputTokens, cachedTokens,
                        cacheWriteTokens, totalTokens(), toolCalls, durationMillis);
    }
}
