// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.conversion;

import org.jetbrains.annotations.NotNull;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.stream.Collectors.toUnmodifiableMap;

/**
 * The office formats the document conversion service reads, each recognized by the lower-case extension of the file name: documents and
 * presentations become a PDF, spreadsheets Markdown.
 */
public enum OfficeFormat {
    DOCUMENT(".doc", ".docx", ".odt", ".rtf", ".ppt", ".pptx", ".odp"),
    SPREADSHEET(".xls", ".xlsx", ".ods");

    private static final Map<String, OfficeFormat> BY_EXTENSION = Arrays.stream(values())
            .flatMap(format -> format.extensions.stream().map(extension -> Map.entry(extension, format)))
            .collect(toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

    private final Set<String> extensions;

    OfficeFormat(String... extensions) {
        this.extensions = Set.of(extensions);
    }

    /** The office format of the file, empty when its extension names none. */
    public static @NotNull Optional<OfficeFormat> of(@NotNull String fileName) {
        return Optional.ofNullable(BY_EXTENSION.get(extensionOf(fileName)));
    }

    /** Returns the lower-case extension with its dot, read from the last path segment only, or an empty string when it has none. */
    public static @NotNull String extensionOf(@NotNull String fileName) {
        var name = lastPathSegment(fileName);
        var dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot).toLowerCase(Locale.ROOT);
    }

    /** Returns the part of the name after its last forward slash or backslash. */
    public static @NotNull String lastPathSegment(@NotNull String fileName) {
        var afterSlash = fileName.substring(fileName.lastIndexOf('/') + 1);
        return afterSlash.substring(afterSlash.lastIndexOf('\\') + 1);
    }
}
