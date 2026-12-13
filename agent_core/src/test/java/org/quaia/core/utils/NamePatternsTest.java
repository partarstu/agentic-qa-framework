// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.regex.PatternSyntaxException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NamePatternsTest {

    @ParameterizedTest
    @ValueSource(strings = {"report", "^spec.*\\.pdf$", "(draft|final)", "a{2,4}b", "[*+]+", "\\(a+\\)+"})
    void compile_shouldAcceptOrdinaryPatterns(String pattern) {
        assertThat(NamePatterns.compile(pattern).pattern()).isEqualTo(pattern);
    }

    @ParameterizedTest
    @ValueSource(strings = {"(a+)+", "(a+)+b", "((a*)*)", "(x(y+))+", "(a*){2,}", "((a+)[\\])]?)+b", "((a+)[[b])]?)+b",
            "((a+)[])]?)+b", "((a+)[^])]?)+b"})
    void compile_shouldRefuseAGroupThatRepeatsInsideARepeatedGroup(String pattern) {
        assertThatThrownBy(() -> NamePatterns.compile(pattern))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Name pattern '%s' quantifies a group that already repeats (e.g. '(a+)+'), which can take exponential time to "
                        + "match. Rewrite it without the nested repetition.", pattern);
    }

    @ParameterizedTest
    @ValueSource(strings = {"(a+)?", "[(a+)+]", "(a+)", "(ab)+", "\\((a)\\)+", "([unclosed", "[](a+)+]", "[^](a+)+]", "[a[(b+)+]]",
            "[(?x)]", "\\\\Qspec", "\\\\c"})
    void requireNoNestedRepetition_shouldAccept_whenNoRepeatedGroupRepeatsAgain(String pattern) {
        assertThatCode(() -> NamePatterns.requireNoNestedRepetition(pattern)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\\Q[\\E(a+)+b]|Q", "(a+)\\Q\\E+b|Q", "((a+)[\\Q\\E])]?)+b|Q", "((a+)[\\Q])\\E]?)+b|Q", "spec\\Q.pdf\\E|Q",
            "\\c[(a+)+b]|c", "\\c\\(?x)(a+) +b|c", "((a+)[\\c])]?)+b|c"
    })
    void compile_shouldRefuseQuotingAndControlEscapes_becauseTheyCouldHideARepetition(String pattern, char escape) {
        assertThatThrownBy(() -> NamePatterns.compile(pattern))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Name pattern '%s' uses '\\%s', which a name pattern cannot use. Rewrite it without quoting (\\Q...\\E) and "
                        + "control escapes (\\c).", pattern, escape);
    }

    @ParameterizedTest
    @ValueSource(strings = {"(?x)(a+) +b", "(?ix:(a+) +b)", "spec(?x-i)a", "\\\\(?x)a", "(?x)(a+)#\n)+b"})
    void compile_shouldRefuseAPatternThatTurnsOnCommentsMode(String pattern) {
        assertThatThrownBy(() -> NamePatterns.compile(pattern))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Name pattern '%s' turns on comments mode (the inline flag 'x'), which a name pattern cannot use. Rewrite it "
                        + "without that flag.", pattern);
    }

    @ParameterizedTest
    @ValueSource(strings = {"(?i)spec", "(?-x)spec", "(?i-x:spec)", "(?<x>spec)", "spec\\(?x", "spec[(?x)]"})
    void compile_shouldAcceptAPattern_whenNoInlineFlagGroupTurnsOnCommentsMode(String pattern) {
        assertThat(NamePatterns.compile(pattern).pattern()).isEqualTo(pattern);
    }

    @Test
    void compile_shouldRefuseAPatternOverTwoHundredCharacters() {
        assertThatThrownBy(() -> NamePatterns.compile("a".repeat(NamePatterns.MAX_PATTERN_LENGTH + 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Name pattern exceeds the 200-character limit.");
    }

    @Test
    void compile_shouldCountCharactersAsCodePoints_whenThePatternHoldsCharactersOutsideTheBasicPlane() {
        var pattern = "😀".repeat(NamePatterns.MAX_PATTERN_LENGTH);

        assertThat(NamePatterns.compile(pattern).matcher("x%s".formatted(pattern)).find()).isTrue();
    }

    @Test
    void compile_shouldRefuseAnInvalidRegularExpression_withTheReason() {
        assertThatThrownBy(() -> NamePatterns.compile("([unclosed"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Invalid name pattern '([unclosed': ")
                .hasCauseInstanceOf(PatternSyntaxException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "spec, Payments_SPEC_v2.pdf",
            "ärger, ÄRGER.pdf",
            "\\d+, Spec ١٢",
            "\\w+_v2, übersicht_V2.docx"
    })
    void compile_shouldMatchAnywhereInTheNameIgnoringCase_withUnicodeCharacterClasses(String pattern, String name) {
        assertThat(NamePatterns.compile(pattern).matcher(name).find()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
            "(?<version>\\d)-\\k<version>, spec 7-7.pdf",
            "\\p{IsCyrillic}+, отчёт.docx",
            "[a-z&&[^b]]pec, Spec.pdf"
    })
    void compile_shouldReadThePatternAsJavaRegexSyntax(String pattern, String name) {
        assertThat(NamePatterns.compile(pattern).matcher(name).find()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"spec{draft}", "(?P<v>\\d)", "a{,2}b"})
    void compile_shouldRefuseAPatternThatIsNoJavaRegex_withTheReason(String pattern) {
        assertThatThrownBy(() -> NamePatterns.compile(pattern))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Invalid name pattern '%s': ".formatted(pattern))
                .hasCauseInstanceOf(PatternSyntaxException.class);
    }

    @Test
    void compile_shouldNotMatch_whenTheAnchoredPatternDoesNotCoverTheName() {
        assertThat(NamePatterns.compile("^spec.*\\.pdf$").matcher("old spec.pdf").find()).isFalse();
    }
}
