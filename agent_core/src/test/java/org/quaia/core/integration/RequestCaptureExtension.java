// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.nio.file.Path;

/**
 * Writes the requests that the {@link FakeChatModel} receives during a test to {@code <directory>/<module>/<TestClass>__<method>.json},
 * where the directory is the value of the system property {@value RequestCapture#DIRECTORY_PROPERTY}; without it, it does nothing.
 */
public final class RequestCaptureExtension implements BeforeEachCallback, AfterEachCallback {
    private final @Nullable Path outputDirectory;
    private final @NotNull String moduleName;

    public RequestCaptureExtension() {
        this(directoryFromProperty(),
                Path.of(System.getProperty("user.dir")).getFileName().toString());
    }

    RequestCaptureExtension(@Nullable Path outputDirectory, @NotNull String moduleName) {
        this.outputDirectory = outputDirectory;
        this.moduleName = moduleName;
    }

    @Override
    public void beforeEach(@NotNull ExtensionContext context) {
        if (outputDirectory != null) {
            RequestCapture.begin(outputDirectory.resolve(moduleName).resolve(fileName(context)));
        }
    }

    @Override
    public void afterEach(@NotNull ExtensionContext context) {
        if (outputDirectory != null) {
            RequestCapture.finish();
        }
    }

    private static @Nullable Path directoryFromProperty() {
        var directory = System.getProperty(RequestCapture.DIRECTORY_PROPERTY);
        return directory == null ? null : Path.of(directory);
    }

    private static @NotNull String fileName(@NotNull ExtensionContext context) {
        return "%s__%s.json".formatted(context.getRequiredTestClass().getSimpleName(), context.getRequiredTestMethod().getName());
    }
}
