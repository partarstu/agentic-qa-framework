// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OpenTelemetryFactoryTest {

    @Test
    void defaultProperties_shouldExportNoMetrics_whenNoOtlpEndpointIsSet() {
        assertThat(OpenTelemetryFactory.defaultProperties(null, "quaia-agent"))
                .containsEntry("otel.metrics.exporter", "none")
                .containsEntry("otel.service.name", "quaia-agent")
                .doesNotContainKey("otel.exporter.otlp.metrics.endpoint");
        assertThat(OpenTelemetryFactory.defaultProperties(" ", "quaia-agent")).containsEntry("otel.metrics.exporter", "none");
    }

    @Test
    void defaultProperties_shouldExportTheMetricsOverOtlpHttpToTheEndpointAsGiven_whenAnOtlpEndpointIsSet() {
        assertThat(OpenTelemetryFactory.defaultProperties(" http://collector:4318/v1/metrics ", "test-execution-agent"))
                .containsEntry("otel.metrics.exporter", "otlp")
                .containsEntry("otel.exporter.otlp.metrics.endpoint", "http://collector:4318/v1/metrics")
                .containsEntry("otel.exporter.otlp.protocol", "http/protobuf")
                .containsEntry("otel.traces.exporter", "none")
                .containsEntry("otel.logs.exporter", "none")
                .containsEntry("otel.service.name", "test-execution-agent");
    }
}
