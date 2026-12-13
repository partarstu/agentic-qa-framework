// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.utils.JsonMappers;

import java.math.BigDecimal;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.ToIntFunction;

import static java.math.RoundingMode.HALF_EVEN;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.a2a.TaskEvents.textFile;

/**
 * Closes the usage accounting of an agent's tasks: it frees the usage a finished task recorded, records it as token metrics and reports
 * it to the caller as the {@code agentUsage} artifact. Thread-safe.
 */
public final class TaskTokenUsage {
    public static final String ARTIFACT_NAME = "agentUsage";
    private static final Logger LOG = LoggerFactory.getLogger(TaskTokenUsage.class);
    private static final String MEDIA_TYPE = "application/json";
    private static final String FILE_NAME = "usage.json";

    private final BudgetManager budgetManager;
    private final GenAiMetrics metrics;
    private final String agentName;
    private final String modelName;
    private final ModelPricing pricing;

    /**
     * @param modelName the model the agent runs on, which names a usage without any operation
     * @param pricing   the prices the cost is estimated with
     */
    public TaskTokenUsage(@NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics, @NotNull String agentName,
                          @NotNull String modelName, @NotNull ModelPricing pricing) {
        this.budgetManager = budgetManager;
        this.metrics = metrics;
        this.agentName = agentName;
        this.modelName = modelName;
        this.pricing = pricing;
    }

    /**
     * Frees the usage the task recorded, logs it per operation and records it as token metrics, whatever the outcome of the task; a
     * failure of the metrics is only logged, because it must not change the outcome. Called while the task's logs are still captured,
     * the log lines reach the caller with them.
     */
    public @NotNull List<TokenUsageRecord> release(@NotNull String taskId) {
        var usage = budgetManager.releaseTask(taskId);
        usage.forEach(record -> LOG.info("Token usage of task {}: {}", taskId, record.toLogLine()));
        try {
            metrics.recordTaskUsage(agentName, usage);
        } catch (RuntimeException e) {
            LOG.error("Failed to record the token usage metrics of task {}.", taskId, e);
        }
        return usage;
    }

    /** Logs the totals and the cost of a successfully finished task. */
    public void logSummary(@NotNull List<TokenUsageRecord> usage) {
        LOG.info(AgentUsage.of(modelName, usage, pricing).summaryLine());
    }

    /** Reports the usage before the task's terminal event; a failure is only logged, because a missing report must not fail the task. */
    public void emit(@NotNull TaskEvents events, @NotNull String taskId, @NotNull List<TokenUsageRecord> usage) {
        try {
            var report = JsonMappers.toJson(AgentUsage.of(modelName, usage, pricing));
            events.artifact(ARTIFACT_NAME, List.of(textFile(MEDIA_TYPE, FILE_NAME, report)));
        } catch (Exception e) {
            LOG.error("Failed to report the token usage of task {}.", taskId, e);
        }
    }

    /**
     * The usage of one task with its indicative cost, as the {@code agentUsage} report shows it: the totals of every model call of the
     * task and one entry per operation and model.
     *
     * @param modelName   the distinct models of the operations, sorted and comma-separated, or the agent's model without an operation
     * @param inputTokens every input token, the cached ones included
     * @param costUsd     the cost of all operations, or {@code null} when one of them is not priced, so that a partial sum is never
     *                    reported
     */
    public record AgentUsage(@NotNull String modelName, int inputTokens, int outputTokens, int totalTokens, int cacheReadTokens,
                             int requests, int toolCalls, @Nullable Double costUsd, @NotNull List<OperationUsage> operations) {
        private static final String MODEL_NAME_SEPARATOR = ", ";

        public AgentUsage {
            operations = List.copyOf(operations);
        }

        /**
         * The usage of one operation and model.
         *
         * @param costUsd the cost, or {@code null} when the model is not priced
         */
        public record OperationUsage(@NotNull String operation, @NotNull String modelName, int requests, int uncachedInputTokens,
                                     int cacheReadTokens, int cacheWriteTokens, int outputTokens, int toolCalls, @Nullable Double costUsd) {

            static OperationUsage of(TokenUsageRecord usage, ModelPricing pricing) {
                var cost = pricing.costUsd(usage.configuredModel(), usage.uncachedInputTokens(), usage.cachedTokens(),
                        usage.cacheWriteTokens(), usage.outputTokens());
                return new OperationUsage(usage.operationName(), usage.configuredModel(), usage.requests(), usage.uncachedInputTokens(),
                        usage.cachedTokens(), usage.cacheWriteTokens(), usage.outputTokens(), usage.toolCalls(),
                        cost.isPresent() ? cost.getAsDouble() : null);
            }
        }

        /**
         * The usage of a task from its records, which come one per operation and model in that order, priced with the given prices.
         *
         * @param agentModelName the model the agent runs on, which names the usage when it has no operation
         */
        public static @NotNull AgentUsage of(@NotNull String agentModelName, @NotNull List<TokenUsageRecord> usage,
                                             @NotNull ModelPricing pricing) {
            var operations = usage.stream().map(record -> OperationUsage.of(record, pricing)).toList();
            int inputTokens = sum(usage, TokenUsageRecord::inputTokens);
            int outputTokens = sum(usage, TokenUsageRecord::outputTokens);
            boolean isEveryOperationPriced = operations.stream().allMatch(operation -> operation.costUsd() != null);
            var costUsd = isEveryOperationPriced ? operations.stream().mapToDouble(OperationUsage::costUsd).sum() : null;
            var modelName = operations.isEmpty() ? agentModelName : modelNamesOf(operations);
            return new AgentUsage(modelName, inputTokens, outputTokens, inputTokens + outputTokens,
                    sum(usage, TokenUsageRecord::cachedTokens), sum(usage, TokenUsageRecord::requests),
                    sum(usage, TokenUsageRecord::toolCalls), costUsd, operations);
        }

        /**
         * The usage of the first file part of an {@code agentUsage} artifact; empty when no artifact reports usage.
         *
         * @throws IllegalArgumentException when that part holds no valid usage
         */
        public static @NotNull Optional<AgentUsage> reportedIn(@NotNull List<Artifact> artifacts) {
            for (var artifact : artifacts) {
                if (!ARTIFACT_NAME.equals(artifact.name())) {
                    continue;
                }
                for (var part : artifact.parts()) {
                    if (part instanceof FilePart(FileWithBytes file, _)) {
                        return Optional.of(JsonMappers.fromJson(new String(Base64.getDecoder().decode(file.bytes()), UTF_8),
                                AgentUsage.class));
                    }
                }
            }
            return Optional.empty();
        }

        /** One log line with the consumed tokens and the cost, rounded to four decimals, or {@code n/a} without one. */
        public @NotNull String summaryLine() {
            var cost = costUsd == null ? "n/a" : "$%s".formatted(new BigDecimal(costUsd).setScale(4, HALF_EVEN).toPlainString());
            return "Token usage [%s]: input=%d, output=%d, total=%d, requests=%d, tool_calls=%d, cost=%s"
                    .formatted(modelName, inputTokens, outputTokens, totalTokens, requests, toolCalls, cost);
        }

        private static String modelNamesOf(List<OperationUsage> operations) {
            return operations.stream().map(OperationUsage::modelName).distinct().sorted().collect(joining(MODEL_NAME_SEPARATOR));
        }

        private static int sum(List<TokenUsageRecord> usage, ToIntFunction<TokenUsageRecord> count) {
            return usage.stream().mapToInt(count).sum();
        }
    }
}
