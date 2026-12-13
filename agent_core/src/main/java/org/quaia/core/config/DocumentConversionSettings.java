// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.Optional;

/**
 * The address, timeout and attempts of the document conversion service and the most worksheets of a workbook the agents have converted.
 */
public record DocumentConversionSettings(@NotNull Optional<String> url, @NotNull Duration timeout, int maxRetries, int maxSheets) {

    public static @NotNull DocumentConversionSettings load(@NotNull ConfigSource source) {
        return new DocumentConversionSettings(
                ConfigSource.nonBlank(source.loadPropertyAsString("document.conversion.service.url", "DOCUMENT_CONVERSION_SERVICE_URL",
                        false)),
                ConfigSource.secondsToDuration(source.loadPropertyAsDouble(
                        "document.conversion.service.timeout.seconds", "DOCUMENT_CONVERSION_SERVICE_TIMEOUT_SECONDS", false).value()),
                source.loadPropertyAsInteger("document.conversion.service.max.retries", "DOCUMENT_CONVERSION_SERVICE_MAX_RETRIES", false)
                        .value(),
                source.loadPropertyAsInteger("document.conversion.max.sheets", "DOCUMENT_CONVERSION_MAX_SHEETS", false).value());
    }
}
