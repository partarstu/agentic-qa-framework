// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.quaia.core.telemetry.GenAiAttributes.AGENT_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.AGENT_OPERATION;
import static org.quaia.core.telemetry.GenAiAttributes.OPERATION_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.PROVIDER_NAME;
import static org.quaia.core.telemetry.GenAiAttributes.REQUEST_MODEL;
import static org.quaia.core.telemetry.GenAiAttributes.TOKEN_TYPE;

class GenAiMetricsTest {
    private static final String METER_NAME = "quaia.gen_ai";
    private static final String TOKEN_USAGE = "gen_ai.client.token.usage";

    private InMemoryMetricReader metricReader;
    private SdkMeterProvider meterProvider;
    private GenAiMetrics metrics;

    @BeforeEach
    void setUp() {
        metricReader = InMemoryMetricReader.create();
        meterProvider = SdkMeterProvider.builder().registerMetricReader(metricReader).build();
        metrics = new GenAiMetrics(OpenTelemetrySdk.builder().setMeterProvider(meterProvider).build(), METER_NAME);
    }

    @AfterEach
    void tearDown() {
        meterProvider.close();
    }

    private static TokenUsageRecord usage(String operationName, int inputTokens, int outputTokens, int cachedTokens, int cacheWriteTokens) {
        return new TokenUsageRecord(operationName, "anthropic", "claude-haiku-5-5", "claude-haiku-5-5", "claude-haiku-5-5-20261001",
                "api.example.org", 3,
                inputTokens, outputTokens, cachedTokens, cacheWriteTokens, 2, 1500);
    }

    private List<HistogramPointData> tokenPoints() {
        return metricReader.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals(TOKEN_USAGE))
                .flatMap(metric -> metric.getHistogramData().getPoints().stream())
                .toList();
    }

    @Test
    void recordTaskUsage_shouldRecordOneDataPointPerOperationAndTokenType() {
        metrics.recordTaskUsage("Incident Creation Agent", List.of(usage("detect_duplicate_bugs", 100, 20, 30, 10), usage("main", 50, 5,
                0, 0)));

        var points = tokenPoints();
        assertThat(points).hasSize(8).allSatisfy(point -> {
            assertThat(point.getAttributes().get(OPERATION_NAME)).isEqualTo("invoke_agent");
            assertThat(point.getAttributes().get(PROVIDER_NAME)).isEqualTo("anthropic");
            assertThat(point.getAttributes().get(REQUEST_MODEL)).isEqualTo("claude-haiku-5-5");
            assertThat(point.getAttributes().get(AGENT_NAME)).isEqualTo("Incident Creation Agent");
            assertThat(point.getCount()).isEqualTo(1);
        });
        assertThat(points)
                .extracting(point -> point.getAttributes().get(AGENT_OPERATION), point -> point.getAttributes().get(TOKEN_TYPE),
                        point -> (int) point.getSum())
                .containsExactlyInAnyOrder(
                        tuple("detect_duplicate_bugs", "input", 100), tuple("detect_duplicate_bugs", "output", 20),
                        tuple("detect_duplicate_bugs", "cache_read", 30), tuple("detect_duplicate_bugs", "cache_creation", 10),
                        tuple("main", "input", 50), tuple("main", "output", 5),
                        tuple("main", "cache_read", 0), tuple("main", "cache_creation", 0));
    }

    @Test
    void recordTaskUsage_shouldNameTheModelIdSentToTheProviderAndNotTheConfiguredName() {
        var usage = new TokenUsageRecord("main", "anthropic", "claude-haiku-5-5", "anthropic:claude-haiku-5-5", "claude-haiku-5-5",
                null, 1, 10, 1, 0, 0, 0, 5);

        metrics.recordTaskUsage("Incident Creation Agent", List.of(usage));

        assertThat(tokenPoints()).isNotEmpty()
                .allSatisfy(point -> assertThat(point.getAttributes().get(REQUEST_MODEL)).isEqualTo("claude-haiku-5-5"));
        assertThat(usage.toAttributes().get(REQUEST_MODEL)).isEqualTo("claude-haiku-5-5");
    }

    @Test
    void recordTaskUsage_shouldRecordNothing_whenTheTaskUsedNoModel() {
        metrics.recordTaskUsage("Incident Creation Agent", List.of());

        assertThat(tokenPoints()).isEmpty();
    }

    @Test
    void recordTaskUsage_shouldRecordWithTheOneInstrumentAcrossTasks() {
        metrics.recordTaskUsage("Incident Creation Agent", List.of(usage("main", 10, 1, 0, 0)));
        metrics.recordTaskUsage("Incident Creation Agent", List.of(usage("main", 20, 2, 0, 0)));

        var tokenMetrics = metricReader.collectAllMetrics().stream().filter(metric -> metric.getName().equals(TOKEN_USAGE)).toList();
        assertThat(tokenMetrics).singleElement()
                .satisfies(metric -> assertThat(metric.getInstrumentationScopeInfo().getName()).isEqualTo(METER_NAME))
                .extracting(MetricData::getHistogramData)
                .satisfies(histogram -> assertThat(histogram.getPoints())
                        .filteredOn(point -> "input".equals(point.getAttributes().get(TOKEN_TYPE)))
                        .singleElement()
                        .satisfies(point -> {
                            assertThat(point.getCount()).isEqualTo(2);
                            assertThat(point.getSum()).isEqualTo(30.0);
                        }));
    }

    @Test
    void recordOperationDuration_shouldRecordTheDurationInSeconds() {
        metrics.recordOperationDuration(usage("execute_precondition", 1, 1, 0, 0).toAttributes(), 1500);

        var points = metricReader.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals("gen_ai.client.operation.duration"))
                .flatMap(metric -> metric.getHistogramData().getPoints().stream())
                .toList();
        assertThat(points).singleElement().satisfies(point -> {
            assertThat(point.getSum()).isEqualTo(1.5, within(0.001));
            assertThat(point.getAttributes().get(OPERATION_NAME)).isEqualTo("execute_precondition");
        });
    }
}
