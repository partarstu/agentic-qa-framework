// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static java.util.regex.Pattern.CASE_INSENSITIVE;
import static java.util.regex.Pattern.UNICODE_CHARACTER_CLASS;

/** Compiles the file and document name patterns, refusing the ones that could hang the matcher. */
public final class NamePatterns {
    static final int MAX_PATTERN_LENGTH = 200;
    // \Q...\E is removed before java.util.regex parses the rest and \cX takes the character after it, so both could hide a repetition.
    private static final String UNSUPPORTED_ESCAPES = "Qc";
    private static final Pattern COMMENTS_FLAG_GROUP = Pattern.compile("\\(\\?[a-zA-Z]*x[a-zA-Z]*[-:)]");

    private NamePatterns() {
    }

    /**
     * The pattern, matched ignoring case anywhere in a name ({@link java.util.regex.Matcher#find()}), with Unicode character classes.
     *
     * @throws IllegalArgumentException if the pattern is longer than 200 characters, quantifies a group that already repeats, uses
     *                                  quoting ({@code \Q...\E}), a control escape ({@code \c}) or comments mode, or is not a valid
     *                                  regular expression
     */
    public static @NotNull Pattern compile(@NotNull String pattern) {
        if (pattern.codePointCount(0, pattern.length()) > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException("Name pattern exceeds the %d-character limit.".formatted(MAX_PATTERN_LENGTH));
        }
        requireNoNestedRepetition(pattern);
        try {
            return Pattern.compile(pattern, CASE_INSENSITIVE | UNICODE_CHARACTER_CLASS);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid name pattern '%s': %s".formatted(pattern, e.getDescription()), e);
        }
    }

    // A repeated group that repeats again makes the backtracking matcher try exponentially many splits of a name. Escapes and character
    // classes are skipped, because a quantifier inside them is a literal; the constructs that could hide a repetition from this reading
    // (quoting, control escapes, comments mode) are refused.
    static void requireNoNestedRepetition(@NotNull String pattern) {
        Deque<Boolean> groupRepeats = new ArrayDeque<>();
        int index = 0;
        while (index < pattern.length()) {
            char character = pattern.charAt(index);
            if (character == '\\') {
                index = afterEscape(pattern, index);
                continue;
            }
            if (character == '[') {
                index = afterCharacterClass(pattern, index);
                continue;
            }
            if (character == '(') {
                requireNoCommentsFlag(pattern, index);
                groupRepeats.push(false);
            } else if (character == ')' && !groupRepeats.isEmpty()) {
                boolean repeats = groupRepeats.pop();
                boolean quantified = isQuantifierAt(pattern, index + 1);
                if (repeats && quantified) {
                    throw new IllegalArgumentException(("Name pattern '%s' quantifies a group that already repeats (e.g. '(a+)+'), which " +
                            "can take exponential time to match. Rewrite it without the nested repetition.").formatted(pattern));
                }
                if (!groupRepeats.isEmpty() && (repeats || quantified)) {
                    groupRepeats.pop();
                    groupRepeats.push(true);
                }
            } else if ((character == '*' || character == '+') && !groupRepeats.isEmpty()) {
                groupRepeats.pop();
                groupRepeats.push(true);
            }
            index++;
        }
    }

    // Ends the class where java.util.regex ends it: escapes are skipped, a nested class counts, and a ']' right after an opening '[' or
    // '[^' is a literal. A class that is not closed runs to the end of the pattern, which java.util.regex then refuses.
    private static int afterCharacterClass(String pattern, int index) {
        int depth = 0;
        int position = index;
        while (position < pattern.length()) {
            char character = pattern.charAt(position);
            if (character == '\\') {
                position = afterEscape(pattern, position);
            } else if (character == '[') {
                depth++;
                position = afterClassOpening(pattern, position + 1);
            } else {
                position++;
                if (character == ']') {
                    depth--;
                    if (depth == 0) {
                        return position;
                    }
                }
            }
        }
        return pattern.length();
    }

    private static int afterClassOpening(String pattern, int position) {
        int afterNegation = pattern.startsWith("^", position) ? position + 1 : position;
        return pattern.startsWith("]", afterNegation) ? afterNegation + 1 : afterNegation;
    }

    private static int afterEscape(String pattern, int index) {
        if (index + 1 < pattern.length() && UNSUPPORTED_ESCAPES.indexOf(pattern.charAt(index + 1)) >= 0) {
            throw new IllegalArgumentException(("Name pattern '%s' uses '\\%c', which a name pattern cannot use. Rewrite it without " +
                    "quoting (\\Q...\\E) and control escapes (\\c).").formatted(pattern, pattern.charAt(index + 1)));
        }
        return index + 2;
    }

    // In comments mode white space or a comment may stand between a group and its quantifier, where this reading would miss it.
    private static void requireNoCommentsFlag(String pattern, int index) {
        if (COMMENTS_FLAG_GROUP.matcher(pattern).region(index, pattern.length()).lookingAt()) {
            throw new IllegalArgumentException(("Name pattern '%s' turns on comments mode (the inline flag 'x'), which a name pattern " +
                    "cannot use. Rewrite it without that flag.").formatted(pattern));
        }
    }

    private static boolean isQuantifierAt(String pattern, int index) {
        if (index >= pattern.length()) {
            return false;
        }
        char character = pattern.charAt(index);
        return character == '*' || character == '+' || character == '{';
    }
}
