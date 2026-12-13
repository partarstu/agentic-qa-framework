// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.content;

import org.jetbrains.annotations.NotNull;

import java.util.regex.Pattern;

/**
 * Trimming by the full Unicode whitespace set (the no-break spaces, U+0085 and the information separators U+001C to U+001F included),
 * the set every stored text is trimmed by. Confluence pads its text with no-break spaces, which {@link String#strip()} keeps, so they
 * would otherwise reach the stored chunks and their fingerprints.
 */
public final class UnicodeWhitespace {
    /** The whitespace class of a pattern compiled with {@code UNICODE_CHARACTER_CLASS}, widened to the same set. */
    static final String PATTERN_CLASS = "[\\s\\x1C-\\x1F]";
    private static final Pattern BLANK_LINE_RUN = Pattern.compile("\n{3,}");
    private static final int NEXT_LINE = 0x85;

    private UnicodeWhitespace() {
    }

    /** Whether the code point is white space; {@link Character#isSpaceChar} adds the no-break spaces to {@link Character#isWhitespace}. */
    public static boolean isWhitespace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == NEXT_LINE;
    }

    /** Whether the text holds nothing but white space. */
    public static boolean isBlank(@NotNull String text) {
        return text.codePoints().allMatch(UnicodeWhitespace::isWhitespace);
    }

    /** Removes the white space at both ends. */
    public static @NotNull String strip(@NotNull String text) {
        return stripTrailing(text.substring(leadingEnd(text)));
    }

    /** Removes the white space at the end. */
    public static @NotNull String stripTrailing(@NotNull String text) {
        int end = text.length();
        while (end > 0 && isWhitespace(text.codePointBefore(end))) {
            end -= Character.charCount(text.codePointBefore(end));
        }
        return text.substring(0, end);
    }

    /** Replaces every run of two or more blank lines by one. */
    public static @NotNull String collapseBlankLineRuns(@NotNull String text) {
        return BLANK_LINE_RUN.matcher(text).replaceAll("\n\n");
    }

    private static int leadingEnd(String text) {
        int start = 0;
        while (start < text.length() && isWhitespace(text.codePointAt(start))) {
            start += Character.charCount(text.codePointAt(start));
        }
        return start;
    }
}
