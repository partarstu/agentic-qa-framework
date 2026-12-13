// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * Reads the Markdown subset that comments carry into blocks: paragraphs split by blank lines with their line breaks kept, bullet and
 * numbered lists nested by indentation, and bold spans; a text without Markdown is one paragraph.
 */
public final class MarkdownBlocks {
    private static final Pattern LIST_ITEM = Pattern.compile("( *)(?:[-*+]|(\\d{1,9})[.)])\\s+(.*)");
    private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*");

    private MarkdownBlocks() {
    }

    /** The blocks of the text in their order; a blank line ends a paragraph, but not a list. */
    public static @NotNull List<Block> parse(@NotNull String markdown) {
        var reader = new Reader();
        markdown.lines().forEach(reader::add);
        return reader.blocks();
    }

    /** The plain and bold spans of a line in their order, without empty ones. */
    public static @NotNull List<Span> spans(@NotNull String line) {
        var spans = new ArrayList<Span>();
        var bold = BOLD.matcher(line);
        var plainStart = 0;
        while (bold.find()) {
            addPlain(line.substring(plainStart, bold.start()), spans);
            spans.add(new Span(bold.group(1), true));
            plainStart = bold.end();
        }
        addPlain(line.substring(plainStart), spans);
        return List.copyOf(spans);
    }

    private static void addPlain(String text, List<Span> spans) {
        if (!text.isEmpty()) {
            spans.add(new Span(text, false));
        }
    }

    /** A paragraph or a list of a Markdown text. */
    public sealed interface Block {
        /** The lines of a paragraph, each stripped. */
        record Paragraph(@NotNull List<String> lines) implements Block {
            public Paragraph {
                lines = List.copyOf(lines);
            }
        }

        /** A bullet or numbered list, whose numbering starts at {@code start}. */
        record ItemList(boolean ordered, int start, @NotNull List<Item> items) implements Block {
            public ItemList {
                items = List.copyOf(items);
            }
        }
    }

    /** A list item: its stripped lines and the lists nested in it. */
    public record Item(@NotNull List<String> lines, @NotNull List<Block.ItemList> lists) {
        public Item {
            lines = List.copyOf(lines);
            lists = List.copyOf(lists);
        }
    }

    /** A run of text of a line, bold or plain. */
    public record Span(@NotNull String text, boolean bold) {
    }

    private static final class Reader {
        private final List<OpenBlock> blocks = new ArrayList<>();
        private final Deque<OpenList> openLists = new ArrayDeque<>();
        private @Nullable OpenParagraph paragraph;
        private boolean afterBlankLine;

        void add(String line) {
            if (line.isBlank()) {
                paragraph = null;
                afterBlankLine = true;
                return;
            }
            var item = LIST_ITEM.matcher(line);
            if (item.matches()) {
                addItem(item.group(1).length(), item.group(2), item.group(3));
            } else if (!openLists.isEmpty() && (!afterBlankLine || indentOf(line) > openLists.getLast().indent)) {
                requireNonNull(openLists.peek()).items.getLast().lines.add(line.strip());
            } else {
                addParagraphLine(line.strip());
            }
            afterBlankLine = false;
        }

        List<Block> blocks() {
            return blocks.stream().map(OpenBlock::toBlock).toList();
        }

        private void addItem(int indent, @Nullable String number, String text) {
            paragraph = null;
            while (!openLists.isEmpty() && requireNonNull(openLists.peek()).indent > indent) {
                openLists.pop();
            }
            var ordered = number != null;
            var current = openLists.peek();
            if (current == null || current.indent < indent || current.ordered != ordered) {
                if (current != null && current.indent == indent) {
                    openLists.pop();
                }
                var list = new OpenList(ordered, indent, ordered ? Integer.parseInt(number) : 1);
                var parent = openLists.peek();
                if (parent == null) {
                    blocks.add(list);
                } else {
                    parent.items.getLast().lists.add(list);
                }
                openLists.push(list);
                current = list;
            }
            current.items.add(new OpenItem(text.strip()));
        }

        private void addParagraphLine(String line) {
            openLists.clear();
            if (paragraph == null) {
                paragraph = new OpenParagraph(new ArrayList<>());
                blocks.add(paragraph);
            }
            paragraph.lines().add(line);
        }

        private static int indentOf(String line) {
            return line.length() - line.stripLeading().length();
        }
    }

    private sealed interface OpenBlock {
        Block toBlock();
    }

    private record OpenParagraph(List<String> lines) implements OpenBlock {
        @Override
        public Block toBlock() {
            return new Block.Paragraph(lines);
        }
    }

    private static final class OpenList implements OpenBlock {
        private final boolean ordered;
        private final int indent;
        private final int start;
        private final List<OpenItem> items = new ArrayList<>();

        OpenList(boolean ordered, int indent, int start) {
            this.ordered = ordered;
            this.indent = indent;
            this.start = start;
        }

        @Override
        public Block.ItemList toBlock() {
            return new Block.ItemList(ordered, start, items.stream().map(OpenItem::toItem).toList());
        }
    }

    private static final class OpenItem {
        private final List<String> lines = new ArrayList<>();
        private final List<OpenList> lists = new ArrayList<>();

        OpenItem(String firstLine) {
            lines.add(firstLine);
        }

        Item toItem() {
            return new Item(lines, lists.stream().map(OpenList::toBlock).toList());
        }
    }
}
