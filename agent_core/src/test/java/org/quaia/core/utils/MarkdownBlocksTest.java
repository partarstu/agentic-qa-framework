// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.api.Test;
import org.quaia.core.utils.MarkdownBlocks.Block.ItemList;
import org.quaia.core.utils.MarkdownBlocks.Block.Paragraph;
import org.quaia.core.utils.MarkdownBlocks.Item;
import org.quaia.core.utils.MarkdownBlocks.Span;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MarkdownBlocksTest {

    @Test
    void parse_shouldSplitParagraphsAtBlankLines_andKeepTheirLinesStripped() {
        assertThat(MarkdownBlocks.parse("  First line\nsecond line\n\n\nThird")).containsExactly(
                new Paragraph(List.of("First line", "second line")), new Paragraph(List.of("Third")));
    }

    @Test
    void parse_shouldNestListsByIndentation_andAddContinuationLinesToTheirItem() {
        var blocks = MarkdownBlocks.parse("""
                - first
                  more of first
                  1. nested
                - second
                """);

        var nested = new ItemList(true, 1, List.of(new Item(List.of("nested"), List.of())));
        assertThat(blocks).containsExactly(new ItemList(false, 1, List.of(new Item(List.of("first", "more of first"), List.of(nested)),
                new Item(List.of("second"), List.of()))));
    }

    @Test
    void parse_shouldKeepTheNumberAnOrderedListStartsWith_andStartANewListForAnotherMarker() {
        assertThat(MarkdownBlocks.parse("3) third\n4) fourth\n- bullet")).containsExactly(
                new ItemList(true, 3, List.of(new Item(List.of("third"), List.of()), new Item(List.of("fourth"), List.of()))),
                new ItemList(false, 1, List.of(new Item(List.of("bullet"), List.of()))));
    }

    @Test
    void parse_shouldKeepAListOpenOverABlankLine_onlyForAnIndentedLine() {
        assertThat(MarkdownBlocks.parse("- item\n\n  indented\n\nafter")).containsExactly(
                new ItemList(false, 1, List.of(new Item(List.of("item", "indented"), List.of()))), new Paragraph(List.of("after")));
    }

    @Test
    void parse_shouldGiveNoBlocks_forABlankText() {
        assertThat(MarkdownBlocks.parse(" \n\n")).isEmpty();
    }

    @Test
    void spans_shouldSplitTheLineIntoPlainAndBoldSpans_withoutEmptyOnes() {
        assertThat(MarkdownBlocks.spans("**Bold** then plain **and bold**")).containsExactly(new Span("Bold", true),
                new Span(" then plain ", false), new Span("and bold", true));
        assertThat(MarkdownBlocks.spans("no ** marks")).containsExactly(new Span("no ** marks", false));
    }
}
