// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.time.Duration;
import java.util.function.Function;

/** The settings of the document conversion service that no other service reads. */
@Singleton
public class DocumentConversionConfig extends AgentConfig {
    private final ConfigProperty<Integer> timeoutSeconds;
    private final ConfigProperty<Integer> concurrency;
    private final ConfigProperty<Long> maxFileBytes;
    private final ConfigProperty<Integer> maxWorksheets;
    private final ConfigProperty<Integer> maxPages;
    private final ConfigProperty<Integer> maxMarkdownCharacters;
    private final ConfigProperty<Integer> renderDpi;

    /**
     * Loads the settings.
     *
     * @throws IllegalArgumentException when a setting is no positive number
     */
    @Inject
    public DocumentConversionConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public DocumentConversionConfig(@NotNull Function<String, String> environment) {
        super(environment);
        this.timeoutSeconds = positiveInteger("conversion.timeout.seconds", "CONVERSION_TIMEOUT_SECONDS");
        this.concurrency = positiveInteger("conversion.concurrency", "CONVERSION_CONCURRENCY");
        this.maxFileBytes = loadProperty("conversion.max.file.bytes", "CONVERSION_MAX_FILE_BYTES", Long::parseLong, false);
        this.maxWorksheets = positiveInteger("conversion.max.worksheets", "CONVERSION_MAX_WORKSHEETS");
        this.maxPages = positiveInteger("conversion.max.pages", "CONVERSION_MAX_PAGES");
        this.maxMarkdownCharacters = positiveInteger("conversion.max.markdown.characters", "CONVERSION_MAX_MARKDOWN_CHARACTERS");
        this.renderDpi = positiveInteger("conversion.render.dpi", "CONVERSION_RENDER_DPI");
        if (maxFileBytes.value() < 1) {
            throw new IllegalArgumentException("CONVERSION_MAX_FILE_BYTES must be positive, but is %d".formatted(maxFileBytes.value()));
        }
    }

    private ConfigProperty<Integer> positiveInteger(String key, String environmentVariable) {
        var property = loadPropertyAsInteger(key, environmentVariable, false);
        if (property.value() < 1) {
            throw new IllegalArgumentException("%s must be positive, but is %d".formatted(environmentVariable, property.value()));
        }
        return property;
    }

    /** The longest conversion of one document, which also bounds the wait for a free conversion slot. */
    public @NotNull Duration getTimeout() {
        return Duration.ofSeconds(timeoutSeconds.value());
    }

    /** The most LibreOffice conversions that run at the same time. */
    public int getConcurrency() {
        return concurrency.value();
    }

    /** The largest file a request may send. */
    public long getMaxFileBytes() {
        return maxFileBytes.value();
    }

    /** The most worksheets of a workbook converted to Markdown, whatever a caller asks for. */
    public int getMaxWorksheets() {
        return maxWorksheets.value();
    }

    /** The most pages of a PDF rendered as images. */
    public int getMaxPages() {
        return maxPages.value();
    }

    /** The most characters of the Markdown of one workbook, which bounds the memory a sparse or wide worksheet takes. */
    public int getMaxMarkdownCharacters() {
        return maxMarkdownCharacters.value();
    }

    /** The resolution of the page images. */
    public int getRenderDpi() {
        return renderDpi.value();
    }
}
