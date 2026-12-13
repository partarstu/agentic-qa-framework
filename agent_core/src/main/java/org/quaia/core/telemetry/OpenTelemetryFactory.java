// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;

import java.util.HashMap;
import java.util.Map;

/**
 * Builds the {@link OpenTelemetry} instance the agent records its metrics with, configured through the standard {@code OTEL_*}
 * environment variables. The metrics go over OTLP/HTTP to the URL in {@code OTEL_EXPORTER_OTLP_ENDPOINT} once it is set and nowhere
 * before, traces and logs are not exported, and the SDK is closed with the bean scope, which flushes the last metrics.
 */
@Factory
public class OpenTelemetryFactory {
    private static final Logger LOG = LoggerFactory.getLogger(OpenTelemetryFactory.class);
    private static final String OTLP_ENDPOINT_VARIABLE = "OTEL_EXPORTER_OTLP_ENDPOINT";

    @Bean(destroyMethod = "close")
    @Singleton
    public OpenTelemetrySdk openTelemetrySdk(AgentConfig agentConfig) {
        var defaults = defaultProperties(System.getenv(OTLP_ENDPOINT_VARIABLE), agentConfig.telemetry().serviceName());
        var sdk = AutoConfiguredOpenTelemetrySdk.builder()
                .addPropertiesSupplier(() -> defaults)
                .build()
                .getOpenTelemetrySdk();
        LOG.info("OpenTelemetry SDK initialised. Metrics exporter: {}",
                System.getenv().getOrDefault("OTEL_METRICS_EXPORTER", defaults.get("otel.metrics.exporter")));
        return sdk;
    }

    /**
     * The settings the standard {@code OTEL_*} variables override: the metrics exporter is on exactly when an endpoint is given, and
     * the endpoint is the complete URL the metrics are posted to, as the QuAIA services use it, not a base URL the SDK extends.
     */
    static Map<String, String> defaultProperties(@Nullable String otlpEndpoint, @NotNull String serviceName) {
        var defaults = new HashMap<String, String>(Map.of(
                "otel.metrics.exporter", "none",
                "otel.exporter.otlp.protocol", "http/protobuf",
                "otel.traces.exporter", "none",
                "otel.logs.exporter", "none",
                "otel.service.name", serviceName));
        if (otlpEndpoint != null && !otlpEndpoint.isBlank()) {
            defaults.put("otel.metrics.exporter", "otlp");
            defaults.put("otel.exporter.otlp.metrics.endpoint", otlpEndpoint.trim());
        }
        return Map.copyOf(defaults);
    }
}
