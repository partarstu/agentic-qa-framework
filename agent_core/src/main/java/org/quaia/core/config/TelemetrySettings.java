// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.telemetry.ModelPricing;

/**
 * @param meterName    the name of the meter the token and call-duration metrics are recorded with
 * @param serviceName  the service name the metrics are exported under, unless the standard OpenTelemetry settings name another
 * @param modelPricing the prices the cost of a task's usage is estimated with; a model without a price has no cost
 */
public record TelemetrySettings(@NotNull String meterName, @NotNull String serviceName, @NotNull ModelPricing modelPricing) {

    public static @NotNull TelemetrySettings load(@NotNull ConfigSource source) {
        return new TelemetrySettings(
                source.loadPropertyAsString("metrics.meter.name", "METRICS_METER_NAME", false).value(),
                source.loadPropertyAsString("otel.service.name", "OTEL_SERVICE_NAME", false).value(),
                source.loadProperty("model.pricing", "MODEL_PRICING", ModelPricing::fromJson, false).value());
    }
}
