// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.utils.NamePatterns;

import java.util.regex.Pattern;

/** The checks of the fields of a {@link SyncRequest}. */
final class SyncRequestFields {

    private SyncRequestFields() {
    }

    /**
     * Returns the value when it is present and matches the pattern whole.
     *
     * @throws IllegalArgumentException naming the field when the value is missing or does not match
     */
    static @NotNull String requireMatching(@Nullable String value, @NotNull Pattern pattern, @NotNull String field) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("%s is required".formatted(field));
        }
        if (!pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("%s '%s' does not match %s".formatted(field, value, pattern.pattern()));
        }
        return value;
    }

    /**
     * Returns the value when it has at most the given number of characters.
     *
     * @throws IllegalArgumentException naming the field when the value is longer
     */
    static @Nullable String requireAtMost(@Nullable String value, int maxCharacters, @NotNull String field) {
        if (value != null && value.codePointCount(0, value.length()) > maxCharacters) {
            throw new IllegalArgumentException("%s is longer than %d characters".formatted(field, maxCharacters));
        }
        return value;
    }

    /**
     * Returns the attachment name pattern when it is usable by {@link NamePatterns#compile}; an empty pattern filters nothing.
     *
     * @throws IllegalArgumentException with the reason when the pattern is too long or cannot be compiled
     */
    static @Nullable String requireUsableNamePattern(@Nullable String pattern) {
        if (pattern != null && !pattern.isEmpty()) {
            NamePatterns.compile(pattern);
        }
        return pattern;
    }
}
