// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.content;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.quaia.rag.content.PageChunker.PageChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

class PageChunkerTest {
    private static final int CHARACTERS_PER_TOKEN = 4;
    private static final int DEFAULT_BUDGET = 512 * CHARACTERS_PER_TOKEN;
    private static final JsonNode REFERENCE = ReferenceCases.read("chunk_cases.json");

    static Stream<Arguments> referenceChunks() {
        var cases = new ArrayList<Arguments>();
        for (var reference : REFERENCE.path("chunks")) {
            for (var entry : reference.path("chunks_by_max_tokens").properties()) {
                var name = "%s at %s tokens".formatted(reference.path("name").asText(), entry.getKey());
                int budget = Integer.parseInt(entry.getKey()) * CHARACTERS_PER_TOKEN;
                cases.add(Arguments.of(name, reference.path("markdown").asText(), reference.path("title").asText(), budget,
                        chunksOf(entry.getValue())));
            }
        }
        return cases.stream();
    }

    static Stream<Arguments> referenceSplits() {
        return StreamSupport.stream(REFERENCE.path("budget_splits").spliterator(), false)
                .map(reference -> Arguments.of(reference.path("text").asText(), reference.path("breadcrumb").asText(),
                        reference.path("budget").asInt(), StreamSupport.stream(reference.path("pieces").spliterator(), false)
                                .map(JsonNode::asText).toList()));
    }

    private static List<PageChunk> chunksOf(JsonNode chunks) {
        return StreamSupport.stream(chunks.spliterator(), false)
                .map(chunk -> new PageChunk(chunk.path("breadcrumb").asText(), chunk.path("text").asText(), chunk.path("index").asInt()))
                .toList();
    }

    private static List<String> breadcrumbs(List<PageChunk> chunks) {
        return chunks.stream().map(PageChunk::breadcrumb).toList();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("referenceChunks")
    void chunk_shouldGiveTheReferenceChunks(String name, String markdown, String title, int budget, List<PageChunk> expected) {
        assertThat(PageChunker.chunk(markdown, title, budget)).containsExactlyElementsOf(expected);
    }

    @ParameterizedTest
    @MethodSource("referenceSplits")
    void splitByBudget_shouldGiveTheReferencePieces(String text, String breadcrumb, int budget, List<String> expected) {
        assertThat(PageChunker.splitByBudget(text, breadcrumb, budget)).containsExactlyElementsOf(expected);
    }

    @Test
    void chunk_shouldCarryTheBreadcrumbOfEverySection() {
        var markdown = "# Page\n\nIntro.\n\n## Alpha\n\nAlpha text.\n\n## Beta\n\n### Gamma\n\nGamma text.\n";

        var chunks = PageChunker.chunk(markdown, "Page", DEFAULT_BUDGET);

        assertThat(chunks).containsExactly(new PageChunk("Page", "Intro.", 0), new PageChunk("Page > Alpha", "Alpha text.", 1),
                new PageChunk("Page > Beta > Gamma", "Gamma text.", 2));
    }

    @Test
    void chunk_shouldMakeNoChunkOfASectionWithoutText() {
        var chunks = PageChunker.chunk("# Page\n\n## Empty\n\n## Full\n\nText here.\n", "Page", DEFAULT_BUDGET);

        assertThat(breadcrumbs(chunks)).containsExactly("Page > Full");
        assertThat(chunks.getFirst().text()).startsWith("Text here.");
    }

    @Test
    void chunk_shouldSplitAnOversizedSectionByParagraphAndWord_withTheBreadcrumbOnEveryPiece() {
        var markdown = "# Page\n\n## Big\n\n%s\n\nShort after.\n".formatted("word ".repeat(400));

        var chunks = PageChunker.chunk(markdown, "Page", 100 * CHARACTERS_PER_TOKEN);

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(breadcrumbs(chunks)).containsOnly("Page > Big");
        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk.text()).contains("Short after."));
        assertThat(chunks).extracting(PageChunk::index).containsExactlyElementsOf(IntStream.range(0, chunks.size()).boxed().toList());
    }

    @Test
    void chunk_shouldFitEveryChunkWithItsBreadcrumbIntoTheBudget() {
        var budget = 10 * CHARACTERS_PER_TOKEN;

        var chunks = PageChunker.chunk("# Page\n\n## S\n\n%s".formatted("word ".repeat(200)), "Page", budget);

        assertThat(chunks).isNotEmpty().allSatisfy(chunk -> assertThat(chunk.content().length()).isLessThanOrEqualTo(budget));
    }

    @Test
    void chunk_shouldKeepSiblingHeadingsSiblings_whenTheFirstHeadingIsNoH2() {
        var markdown = "# Page\n\n### One\n\nA.\n\n### Two\n\nB.\n\n##### Deep\n\nC.\n\n### Three\n\nD.\n";

        assertThat(breadcrumbs(PageChunker.chunk(markdown, "Page", DEFAULT_BUDGET)))
                .containsExactly("Page > One", "Page > Two", "Page > Two > Deep", "Page > Three");
    }

    @Test
    void chunk_shouldLeaveNoGapForASkippedLevel() {
        assertThat(breadcrumbs(PageChunker.chunk("# Page\n\n### Empty\n\n##### Child\n\nText.\n", "Page", DEFAULT_BUDGET)))
                .containsExactly("Page > Empty > Child");
    }

    @Test
    void chunk_shouldNotTakeACommentLineInCodeForAHeading() {
        var chunks = PageChunker.chunk("# Page\n\n### Code\n\n```python\n# not a heading\nx = 1\n```\n", "Page", DEFAULT_BUDGET);

        assertThat(breadcrumbs(chunks)).containsExactly("Page > Code");
        assertThat(chunks.getFirst().text()).contains("# not a heading");
    }

    @Test
    void chunk_shouldSplitAnOversizedListBetweenItsItems() {
        var items = IntStream.range(0, 20).mapToObj(index -> "- item %02d %s".formatted(index, "w".repeat(20))).collect(joining("\n"));

        var chunks = PageChunker.chunk("# Page\n\n### List\n\n%s\n".formatted(items), "Page", 30 * CHARACTERS_PER_TOKEN);

        assertThat(chunks).hasSizeGreaterThan(1)
                .allSatisfy(chunk -> assertThat(chunk.text().split("\n", -1)).allSatisfy(line -> assertThat(line).startsWith("- item")));
    }

    @Test
    void chunk_shouldCutAWordLongerThanTheBudgetAtTheBudget() {
        var chunks = PageChunker.chunk("# Page\n\n### Long\n\n%s".formatted("x".repeat(5000)), "Page", 100 * CHARACTERS_PER_TOKEN);

        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.content().length()).isLessThanOrEqualTo(400));
        assertThat(chunks.stream().map(PageChunk::text).collect(joining())).isEqualTo("x".repeat(5000));
    }

    @Test
    void chunk_shouldYieldNoChunks_whenThereIsNoContent() {
        assertThat(PageChunker.chunk("", "Page", DEFAULT_BUDGET)).isEmpty();
        assertThat(PageChunker.chunk("# Page\n", "Page", DEFAULT_BUDGET)).isEmpty();
    }

    @Test
    void chunk_shouldGiveThePreambleThePageTitleAsItsBreadcrumb_andRestartThePathAtAnH1() {
        var chunks = PageChunker.chunk("Preamble.\n\n# Page\n\n## A\n\na.\n\n# Other title\n\n### B\n\nb.\n", "Page", DEFAULT_BUDGET);

        assertThat(breadcrumbs(chunks)).containsExactly("Page", "Page > A", "Page > B");
    }

    @Test
    void chunk_shouldEmbedTheBreadcrumbABlankLineAndTheText() {
        assertThat(new PageChunk("Page > A", "text", 0).content()).isEqualTo("Page > A\n\ntext");
    }

    @Test
    void splitByBudget_shouldCountCodePoints_notUtf16Units() {
        var emoji = "\uD83D\uDE00";
        var text = emoji.repeat(10);

        var pieces = PageChunker.splitByBudget(text, "b", 7);

        assertThat(pieces).containsExactly(emoji.repeat(4), emoji.repeat(4), emoji.repeat(2));
    }

    @Test
    void splitByBudget_shouldLeaveAtLeastOneCharacterPerPiece_whenTheBreadcrumbExceedsTheBudget() {
        assertThat(PageChunker.splitByBudget("abc", "a breadcrumb longer than the budget", 10)).containsExactly("a", "b", "c");
    }
}
