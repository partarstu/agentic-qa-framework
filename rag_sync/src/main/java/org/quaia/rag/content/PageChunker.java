// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.content;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static java.util.regex.Pattern.DOTALL;
import static java.util.regex.Pattern.MULTILINE;
import static java.util.regex.Pattern.UNICODE_CHARACTER_CLASS;
import static java.util.regex.Pattern.UNIX_LINES;
import static org.quaia.rag.content.UnicodeWhitespace.PATTERN_CLASS;
import static org.quaia.rag.content.UnicodeWhitespace.isBlank;
import static org.quaia.rag.content.UnicodeWhitespace.strip;

/**
 * Splits a page's Markdown along its headings into chunks below their breadcrumbs ({@code <page title> > <section> > <subsection>}),
 * each fitting the character budget with its breadcrumb; lengths count code points.
 */
public final class PageChunker {
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})%s+(.+?)%s*$".formatted(PATTERN_CLASS, PATTERN_CLASS),
            MULTILINE | UNIX_LINES | UNICODE_CHARACTER_CLASS);
    private static final Pattern FENCED_CODE = Pattern.compile("^```.*?^```", MULTILINE | DOTALL | UNIX_LINES);
    private static final String BREADCRUMB_SEPARATOR = " > ";
    // The blank line between a breadcrumb and its text, which counts against the budget.
    private static final int BREADCRUMB_GAP = 2;

    private PageChunker() {
    }

    /**
     * Splits the Markdown into chunks: the h1 stands for the page title, a section without text yields no chunk but stays in the
     * breadcrumbs of its subsections, and a section over the budget is split into several chunks with the same breadcrumb.
     */
    public static @NotNull List<PageChunk> chunk(@NotNull String markdown, @NotNull String pageTitle, int characterBudget) {
        var chunks = new ArrayList<PageChunk>();
        for (var section : sections(markdown)) {
            if (section.text().isEmpty()) {
                continue;
            }
            var breadcrumb = section.headingPath().isEmpty()
                    ? pageTitle
                    : "%s%s%s".formatted(pageTitle, BREADCRUMB_SEPARATOR, section.headingPath());
            for (var piece : splitByBudget(section.text(), breadcrumb, characterBudget)) {
                chunks.add(new PageChunk(breadcrumb, piece, chunks.size()));
            }
        }
        return chunks;
    }

    /**
     * Splits the text so that each piece fits the character budget together with the breadcrumb and the blank line after it: greedily
     * by blank-line blocks, an oversized block between its lines, an oversized line between words, a word over the budget at the budget.
     */
    public static @NotNull List<String> splitByBudget(@NotNull String text, @NotNull String breadcrumb, int characterBudget) {
        if (text.isEmpty()) {
            return List.of();
        }
        int textBudget = Math.max(characterBudget - length(breadcrumb) - BREADCRUMB_GAP, 1);
        return length(text) <= textBudget ? List.of(text) : splitBlocks(text, textBudget);
    }

    // A heading inside fenced code (a comment line starting with '#') is no heading.
    private static List<Section> sections(String markdown) {
        var fences = FENCED_CODE.matcher(markdown).results().toList();
        var headings = HEADING.matcher(markdown).results()
                .filter(heading -> fences.stream().noneMatch(fence -> fence.start() <= heading.start() && heading.start() < fence.end()))
                .toList();
        if (headings.isEmpty()) {
            var body = strip(markdown);
            return body.isEmpty() ? List.of() : List.of(new Section("", body));
        }
        var sections = new ArrayList<Section>();
        var preamble = strip(markdown.substring(0, headings.getFirst().start()));
        if (!preamble.isEmpty()) {
            sections.add(new Section("", preamble));
        }
        var openHeadings = new ArrayList<OpenHeading>();
        for (int index = 0; index < headings.size(); index++) {
            var heading = headings.get(index);
            int end = index + 1 < headings.size() ? headings.get(index + 1).start() : markdown.length();
            sections.add(new Section(headingPath(openHeadings, heading), strip(markdown.substring(heading.end(), end))));
        }
        return sections;
    }

    // The h1 is the page title and starts the path afresh; a deeper heading closes every open heading at its level or below it.
    private static String headingPath(List<OpenHeading> openHeadings, MatchResult heading) {
        int level = heading.group(1).length();
        if (level == 1) {
            openHeadings.clear();
            return "";
        }
        while (!openHeadings.isEmpty() && openHeadings.getLast().level() >= level) {
            openHeadings.removeLast();
        }
        openHeadings.add(new OpenHeading(level, strip(heading.group(2))));
        return String.join(BREADCRUMB_SEPARATOR, openHeadings.stream().map(OpenHeading::title).toList());
    }

    private static List<String> splitBlocks(String text, int budget) {
        var pieces = new ArrayList<String>();
        var current = "";
        for (var block : blocks(text)) {
            var candidate = current.isEmpty() ? block : "%s\n\n%s".formatted(current, block);
            if (length(candidate) <= budget) {
                current = candidate;
                continue;
            }
            if (!current.isEmpty()) {
                pieces.add(current);
            }
            if (length(block) <= budget) {
                current = block;
            } else {
                pieces.addAll(splitLines(block, budget));
                current = "";
            }
        }
        if (!current.isEmpty()) {
            pieces.add(current);
        }
        return pieces;
    }

    // Consecutive non-blank lines stay one block, so a list or a table is not shredded across chunks.
    private static List<String> blocks(String text) {
        var blocks = new ArrayList<String>();
        var current = new ArrayList<String>();
        for (var line : text.split("\n", -1)) {
            if (!isBlank(line)) {
                current.add(line);
            } else if (!current.isEmpty()) {
                blocks.add(String.join("\n", current));
                current.clear();
            }
        }
        if (!current.isEmpty()) {
            blocks.add(String.join("\n", current));
        }
        return blocks;
    }

    private static List<String> splitLines(String block, int budget) {
        var pieces = new ArrayList<String>();
        var current = "";
        for (var line : block.split("\n", -1)) {
            var candidate = current.isEmpty() ? line : "%s\n%s".formatted(current, line);
            if (length(candidate) <= budget) {
                current = candidate;
                continue;
            }
            if (!current.isEmpty()) {
                pieces.add(current);
            }
            if (length(line) <= budget) {
                current = line;
            } else {
                var words = splitWords(line, budget);
                pieces.addAll(words.subList(0, Math.max(words.size() - 1, 0)));
                current = words.isEmpty() ? "" : words.getLast();
            }
        }
        if (!current.isEmpty()) {
            pieces.add(current);
        }
        return pieces;
    }

    private static List<String> splitWords(String line, int budget) {
        var pieces = new ArrayList<String>();
        var current = "";
        for (var word : line.split(" ", -1)) {
            var candidate = current.isEmpty() ? word : "%s %s".formatted(current, word);
            if (length(candidate) <= budget) {
                current = candidate;
                continue;
            }
            if (!current.isEmpty()) {
                pieces.add(current);
            }
            var rest = word;
            while (length(rest) > budget) {
                int cut = rest.offsetByCodePoints(0, budget);
                pieces.add(rest.substring(0, cut));
                rest = rest.substring(cut);
            }
            current = rest;
        }
        if (!current.isEmpty()) {
            pieces.add(current);
        }
        return pieces;
    }

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private record Section(String headingPath, String text) {
    }

    private record OpenHeading(int level, String title) {
    }

    /**
     * One chunk of a page body below its breadcrumb.
     *
     * @param index the 0-based index of the chunk within its page
     */
    public record PageChunk(@NotNull String breadcrumb, @NotNull String text, int index) {

        /** The text that is embedded: the breadcrumb, a blank line and the chunk's text. */
        public @NotNull String content() {
            return "%s\n\n%s".formatted(breadcrumb, text);
        }
    }
}
