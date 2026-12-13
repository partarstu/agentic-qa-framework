// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.content;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class UnicodeWhitespaceTest {

    @Test
    void strip_shouldRemoveEveryKindOfWhiteSpaceAtBothEnds() {
        assertThat(UnicodeWhitespace.strip("\u0085\u00A0 inner\u00A0text \u3000")).isEqualTo("inner\u00A0text");
        assertThat(UnicodeWhitespace.stripTrailing("  lead\u2007 ")).isEqualTo("  lead");
    }

    @ParameterizedTest
    @ValueSource(ints = {'\t', '\n', 0x0B, '\f', '\r', 0x1C, 0x1F, ' ', 0x85, 0xA0, 0x1680, 0x2000, 0x2007, 0x200A, 0x2028, 0x2029, 0x202F,
            0x205F, 0x3000})
    void isWhitespace_shouldAcceptEveryUnicodeWhiteSpace(int codePoint) {
        assertThat(UnicodeWhitespace.isWhitespace(codePoint)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {'a', 0x200B, 0x180E, 0xFEFF, 0xE000})
    void isWhitespace_shouldRejectCharactersThatAreNoWhiteSpace(int codePoint) {
        assertThat(UnicodeWhitespace.isWhitespace(codePoint)).isFalse();
    }

    @Test
    void isBlank_shouldBeTrueOnlyForTextOfWhiteSpaceAlone() {
        assertThat(UnicodeWhitespace.isBlank("")).isTrue();
        assertThat(UnicodeWhitespace.isBlank(" \u00A0\t")).isTrue();
        assertThat(UnicodeWhitespace.isBlank(" x ")).isFalse();
    }

    @Test
    void collapseBlankLineRuns_shouldLeaveOneBlankLineOfEveryRun() {
        assertThat(UnicodeWhitespace.collapseBlankLineRuns("a\n\n\n\nb\n\nc\n\n\n")).isEqualTo("a\n\nb\n\nc\n\n");
    }
}
