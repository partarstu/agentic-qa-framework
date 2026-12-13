// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.content;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

class PageMarkdownTest {
    private static final String CODE_MACRO = """
            <ac:structured-macro ac:name="code">%s<ac:plain-text-body><![CDATA[%s]]></ac:plain-text-body></ac:structured-macro>""";

    static Stream<Arguments> referenceCases() {
        return StreamSupport.stream(ReferenceCases.read("markdown_cases.json").spliterator(), false)
                .map(node -> Arguments.of(node.path("name").asText(), node.path("body").asText(), node.path("title").asText(),
                        node.path("markdown").asText()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("referenceCases")
    void render_shouldGiveTheReferenceMarkdown_forEveryReferenceBody(String name, String body, String title, String markdown) {
        assertThat(PageMarkdown.render(body, title)).isEqualTo(markdown);
    }

    private static String render(String body) {
        return PageMarkdown.render(body, "T");
    }

    private static String macro(String name, String body, String parameters) {
        var richBody = body.isEmpty() ? "" : "<ac:rich-text-body>%s</ac:rich-text-body>".formatted(body);
        return "<ac:structured-macro ac:name=\"%s\">%s%s</ac:structured-macro>".formatted(name, parameters, richBody);
    }

    private static String parameter(String name, String value) {
        return "<ac:parameter ac:name=\"%s\">%s</ac:parameter>".formatted(name, value);
    }

    private static String[] lines(String markdown) {
        return markdown.split("\n", -1);
    }

    @Nested
    class PageStructure {

        @Test
        void render_shouldPutTheBodyBelowItsTitle_andShiftEveryHeadingOneLevelDown() {
            var markdown = PageMarkdown.render("<h1>Title</h1><p>Intro text.</p><h2>Section</h2><h5>Five</h5><h6>Six</h6>", "Page");

            assertThat(markdown).isEqualTo("# Page\n\n## Title\n\nIntro text.\n\n### Section\n\n###### Five\n\n###### Six");
        }

        @Test
        void render_shouldReturnAnEmptyText_whenTheBodyRendersToNothing() {
            var body = "<p> </p><ac:placeholder>x</ac:placeholder>%s".formatted(macro("toc", "", ""));

            assertThat(PageMarkdown.render(body, "Page")).isEmpty();
            assertThat(PageMarkdown.render("", "Page")).isEmpty();
        }

        @Test
        void render_shouldKeepHeadingsParagraphsAndLists() {
            var markdown = PageMarkdown.render("""
                    <h1>Title</h1><p>Intro text.</p><h2>Section</h2><ul><li>one</li><li>two</li></ul>\
                    <ol><li>first</li><li>second</li></ol>""", "Title");

            assertThat(markdown).startsWith("# Title").contains("## Section", "Intro text.", "- one", "- two", "1. first", "2. second");
        }

        @Test
        void render_shouldDropAnEmptyHeading() {
            assertThat(render("<h3>  </h3><p>x</p>")).isEqualTo("# T\n\nx");
        }
    }

    @Nested
    class InlineAndVerbatimText {

        @Test
        void render_shouldMarkEmphasisAndInlineCode_andDropEmptyElements() {
            var markdown = render("""
                    <p>a<br/>b <strong>bold</strong> <b>b2</b> <em>em</em> <i>it</i> <code>x</code> <strong> </strong><em></em></p>""");

            assertThat(markdown).isEqualTo("# T\n\na\nb **bold** **b2** *em* *it* `x`");
        }

        @Test
        void render_shouldKeepWhatFollowsAnUnclosedLineBreak() {
            assertThat(render("<p>first<br>second</p><p>third</p>")).isEqualTo("# T\n\nfirst\nsecond\n\nthird");
        }

        @Test
        void render_shouldKeepTheCodeMacroBodyWithItsLanguage_fromTheDefaultParameter() {
            var markdown = render(CODE_MACRO.formatted("<ac:default-parameter>python</ac:default-parameter>", "print('hi')"));

            assertThat(markdown).contains("```python", "print('hi')");
        }

        @Test
        void render_shouldKeepTheIndentationAndBlankLinesOfCodeAndPreformattedText() {
            var code = CODE_MACRO.formatted(parameter("language", "python"), "def f():\n    if x:\n\n        return 1\n\treturn 2");
            var noFormat = """
                    <ac:structured-macro ac:name="noformat"><ac:plain-text-body><![CDATA[first
                      second]]></ac:plain-text-body></ac:structured-macro>""";

            var markdown = render("%s%s<pre>a\n  b</pre>".formatted(code, noFormat));

            assertThat(markdown).contains("```python\ndef f():\n    if x:\n\n        return 1\n    return 2\n```", "first\n  second",
                    "```\na\n  b\n```");
        }

        @Test
        void render_shouldRenderACodeMacroWithoutABodyAsNothing() {
            assertThat(render("%s<p>x</p>".formatted(macro("code", "", parameter("language", "java"))))).isEqualTo("# T\n\nx");
        }

        @Test
        void render_shouldShowATimeAsItsDatetime_andALinkAsItsText() {
            assertThat(render("<p>at <time datetime=\"2026-01-01\">ignored</time> <a href=\"https://x\"> Link text </a></p>"))
                    .isEqualTo("# T\n\nat 2026-01-01 Link text");
        }

        @Test
        void render_shouldDecodeVerbatimTextOnce_andKeepCdataAsWritten() {
            var code = CODE_MACRO.formatted("", "if (a &amp;&amp; b) url?x=1&para=2");

            var markdown = render("%s<pre>&amp;lt;b&amp;gt;</pre><p><code>&amp;amp;</code></p>".formatted(code));

            assertThat(markdown).isEqualTo("# T\n\n```\nif (a &amp;&amp; b) url?x=1&para=2\n```\n\n```\n&lt;b&gt;\n```\n\n`&amp;`");
        }
    }

    @Nested
    class Lists {

        @Test
        void render_shouldKeepTheNestingAndNumberingOfLists() {
            var lines = lines(render("""
                    <ul><li>Alpha<ul><li>Alpha-1<ul><li>Alpha-1-a</li></ul></li><li>Alpha-2</li></ul></li><li>Beta</li></ul>\
                    <ol><li>First<ol><li>First-a</li><li>First-b</li></ol></li><li>Second</li></ol>"""));

            assertThat(lines).contains("- Alpha", "    - Alpha-1", "        - Alpha-1-a", "    - Alpha-2", "- Beta", "1. First",
                    "    1. First-a", "    2. First-b", "2. Second");
        }

        @Test
        void render_shouldDropEmptyItems_keepingTheNumbersOfTheOthers_andJoinTheBlocksOfAnItem() {
            assertThat(render("<ol><li>one</li><li> </li><li><p>three a</p><p>three b</p></li><li>four</li></ol>"))
                    .isEqualTo("# T\n\n1. one\n3. three a\n    \n    three b\n4. four");
        }
    }

    @Nested
    class Tables {

        @Test
        void render_shouldRenderATableAsMarkdown() {
            var markdown = render("<table><tr><th>Key</th><th>Value</th></tr><tr><td>a</td><td>1</td></tr></table>");

            assertThat(markdown).contains("| Key | Value |", "| --- | --- |", "| a | 1 |");
        }

        @Test
        void render_shouldPutHeaderCellsFirst_padRowsToTheWidest_andJoinTheLinesOfACell() {
            var markdown = render("""
                    <table><tr><td>d1</td><th>h1</th></tr><tr><td>only</td></tr>\
                    <tr><td>line<br/>break</td><td>x</td><td>y</td></tr><tr></tr></table><table><tr></tr></table>""");

            assertThat(markdown).isEqualTo("# T\n\n| h1 | d1 |  |\n| --- | --- | --- |\n| only |  |  |\n| line break | x | y |");
        }
    }

    @Nested
    class Macros {

        @ParameterizedTest
        @ValueSource(strings = {"toc", "table-of-contents", "children", "page-tree", "pagetree", "attachments", "jiraissues", "jira",
                "recently-updated", "recentlyupdated", "listlabels", "contentbylabel", "blog-posts", "spacejump", "spaceslist", "nav",
                "navigation", "tasklist", "action", "spaces", "navmap", "TOC"})
        void render_shouldDropNavigationMacros(String name) {
            assertThat(render("%s<p>Kept.</p>".formatted(macro(name, "<p>Children listing</p>", "")))).isEqualTo("# T\n\nKept.");
        }

        @Test
        void render_shouldShowAStatusAsItsTitle_andADateAsItsFirstParameter() {
            var status = macro("status", "", parameter("colour", "Yellow") + parameter("title", "IN REVIEW"));
            var date = macro("date", "", parameter("value", "2026-01-02") + parameter("x", "y"));

            var markdown = render("<p>State: %s due <time datetime=\"2026-12-24\" /> on %s</p>".formatted(status, date));

            assertThat(markdown).contains("State: IN REVIEW due 2026-12-24 on 2026-01-02").doesNotContain("Yellow", "y\n");
        }

        @ParameterizedTest
        @ValueSource(strings = {"view-file", "viewpdf", "viewdoc", "viewxls", "viewppt"})
        void render_shouldShowAFileMacroAsItsFileReference(String name) {
            var fileMacro = macro(name, "", parameter("name", "<ri:attachment ri:filename=\"spec.pdf\" />"));

            assertThat(render("%s<p>after</p>".formatted(fileMacro))).isEqualTo("# T\n\n[image: spec.pdf]\n\nafter");
        }

        @Test
        void render_shouldKeepTheBodyOfAContainerMacro() {
            assertThat(render(macro("info", "<p>Note text.</p>", ""))).contains("Note text.");
        }

        @ParameterizedTest
        @ValueSource(strings = {"info", "note", "warning", "tip", "panel", "expand", "section", "column"})
        void render_shouldQuoteEveryLineOfABox_andLeaveOutItsParameters(String box) {
            var raw = macro(box, "<p>First paragraph.</p><p>Second paragraph.</p><ul><li>item</li></ul>",
                    parameter("width", "50%") + parameter("borderColor", "red"));

            var contentLines = Arrays.stream(lines(render(raw))).filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();

            assertThat(contentLines).containsExactly("> First paragraph.", ">", "> Second paragraph.", ">", "> - item");
        }

        @Test
        void render_shouldKeepTheTitleOfABoxAsItsFirstQuotedLine() {
            assertThat(render(macro("panel", "<p>Body.</p>", parameter("title", "Panel Title")))).contains("> Panel Title\n>\n> Body.");
        }

        @Test
        void render_shouldNestTheQuotesOfNestedBoxes() {
            assertThat(render(macro("section", macro("column", "<p>Left</p>", parameter("width", "50%")), ""))).contains("> > Left");
        }

        @Test
        void render_shouldKeepTheParametersOfANestedMacroApartFromItsParents() {
            var raw = macro("panel", macro("info", "<p>Inner</p>", parameter("title", "Inner Title")), parameter("title", "Outer"));

            assertThat(render(raw)).isEqualTo("# T\n\n> Outer\n>\n> > Inner Title\n> >\n> > Inner");
        }

        @Test
        void render_shouldKeepTheRichBodyOfAnUnknownMacro_andDropOneWithoutABody() {
            assertThat(render(macro("mystery", "<p>Mystery content</p>", ""))).contains("Mystery content");
            assertThat(render("<ac:structured-macro ac:name=\"mystery\" ac:schema-version=\"1\"/>")).isEmpty();
        }

        @Test
        void render_shouldKeepThePlainBodyOfAnUnknownMacro_whenItsRichBodyIsEmpty() {
            var raw = """
                    <ac:structured-macro ac:name="empty-body"><ac:rich-text-body></ac:rich-text-body>\
                    <ac:plain-text-body>plain fallback</ac:plain-text-body></ac:structured-macro>""";

            assertThat(render(raw)).isEqualTo("# T\n\nplain fallback");
        }

        @Test
        void render_shouldLogAnUnknownMacroWithoutABodyAtDebugLevel() {
            var logger = (Logger) LoggerFactory.getLogger(PageMarkdown.class);
            var appender = new ListAppender<ILoggingEvent>();
            appender.start();
            var previousLevel = logger.getLevel();
            logger.setLevel(Level.DEBUG);
            logger.addAppender(appender);
            try {
                render("<ac:structured-macro ac:name=\"Mystery\"/>");
            } finally {
                logger.detachAppender(appender);
                logger.setLevel(previousLevel);
            }

            assertThat(appender.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
                assertThat(event.getFormattedMessage()).isEqualTo("Dropping unknown macro 'mystery' without a content body.");
            });
        }
    }

    @Nested
    class Quotes {

        @Test
        void render_shouldQuoteLayoutCells() {
            var markdown = render("""
                    <ac:layout><ac:layout-section ac:type="two_equal"><ac:layout-cell><p>Left</p></ac:layout-cell>\
                    <ac:layout-cell><p>Right</p></ac:layout-cell></ac:layout-section></ac:layout><p>After</p>""");

            assertThat(markdown).isEqualTo("# T\n\n> Left\n\n> Right\n\nAfter");
        }
    }

    @Nested
    class ImagesAndLinks {

        @Test
        void render_shouldKeepLinkTexts_andRenderImagesByFileName() {
            var markdown = render("""
                    <p><a href="https://x">Link text</a></p>\
                    <p><ac:image><ri:attachment ri:filename="diagram.png"></ri:attachment></ac:image></p>""");

            assertThat(markdown).contains("Link text", "[image: diagram.png]");
        }

        @Test
        void render_shouldRenderShownFilesAndImagesByFileName() {
            var viewFile = macro("view-file", "", parameter("name", "<ri:attachment ri:filename=\"spec.pdf\" />"));
            var markdown = render("""
                    %s<p><ac:image><ri:url ri:value="https://example.com/a%%20b/pic.png" /></ac:image> \
                    <ac:image><ri:attachment ri:filename="diagram.png" /></ac:image></p>""".formatted(viewFile));

            assertThat(markdown).contains("[image: spec.pdf]", "[image: pic.png]", "[image: diagram.png]")
                    .doesNotContain("[image: a b/pic.png]");
        }

        @Test
        void render_shouldNameAnImageFromAUrlByItsDecodedLastPathSegment_orByTheWholeUrl() {
            var markdown = render("""
                    <p><ac:image><ri:url ri:value="https://example.com/a%20b/pic%C3%A9.png?x=1#f" /></ac:image> \
                    <ac:image><ri:url ri:value="https://example.com/dir/" /></ac:image> \
                    <ac:image ac:default-parameter="default.png"></ac:image> \
                    <ac:image><ri:url ri:value="plain+name%2" /></ac:image></p>""");

            assertThat(markdown).isEqualTo("""
                    # T

                    [image: pic\u00e9.png] [image: https://example.com/dir/] [image: default.png] [image: plain+name%2]""");
        }

        @Test
        void render_shouldLeaveTheParametersOfTheLastPathSegmentOutOfAnImageName_forTheSchemesThatHaveThem() {
            var markdown = render("""
                    <p><ac:image><ri:url ri:value="https://x/img/pic.png;v=2" /></ac:image> \
                    <ac:image><ri:url ri:value="https://x/img/;v=2" /></ac:image> \
                    <ac:image><ri:url ri:value="data:x/y.png;base64" /></ac:image> \
                    <ac:image><ri:url ri:value=" \thttps://x/a\tb/c.png" /></ac:image></p>""");

            assertThat(markdown).isEqualTo("# T\n\n[image: pic.png] [image: https://x/img/;v=2] [image: y.png;base64] [image: c.png]");
        }

        @Test
        void render_shouldRenderLinksAsTheirTextOrTarget() {
            var markdown = render("""
                    <p><ac:link><ri:attachment ri:filename="data.csv" /><ac:link-body>the data</ac:link-body></ac:link> \
                    <ac:link><ri:attachment ri:filename="x.pdf" /></ac:link> \
                    <ac:link><ri:page ri:content-title="Other Page" /></ac:link> after</p>""");

            assertThat(markdown).contains("the data [image: x.pdf] Other Page after");
        }

        @Test
        void render_shouldKeepTheTextOfAPlainTextLinkBodyInCdata() {
            var markdown = render("""
                    <p><ac:link><ri:page ri:content-title="Other"/>\
                    <ac:plain-text-link-body><![CDATA[Link text]]></ac:plain-text-link-body></ac:link></p>""");

            assertThat(markdown).isEqualTo("# T\n\nLink text");
        }
    }

    @Nested
    class DroppedContent {

        @Test
        void render_shouldDropPlaceholders() {
            var markdown = render("<p>Before<ac:placeholder>Screenshot here</ac:placeholder>After.</p>");

            assertThat(markdown).contains("BeforeAfter.").doesNotContain("Screenshot here");
        }

        @Test
        void render_shouldLeaveOutTaskLists() {
            var markdown = render("""
                    <p>Before</p><ac:task-list><ac:task><ac:task-id>1</ac:task-id><ac:task-status>incomplete</ac:task-status>\
                    <ac:task-body>Do it</ac:task-body></ac:task></ac:task-list><p>After</p>""");

            assertThat(markdown).contains("Before", "After").doesNotContain("Do it", "incomplete");
        }

        @Test
        void render_shouldLeaveOutStrayParametersAndComments_andKeepCdataText() {
            var markdown = render("<p>x<ac:parameter ac:name=\"a\">p</ac:parameter>y<!-- a comment --> <![CDATA[a > b]]></p>");

            assertThat(markdown).isEqualTo("# T\n\nxy a > b");
        }
    }

    @Nested
    class OtherElements {

        @Test
        void render_shouldRenderTheChildrenOfEveryElementWithoutARuleOfItsOwn() {
            var markdown = render("""
                    <div><span>a</span> <x:y>b</x:y> <ac:emoticon ac:name="smile"/></div>\
                    <table><tbody><tr><td>c</td></tr></tbody></table><hr/><p>after hr</p>""");

            assertThat(markdown).isEqualTo("# T\n\na b\n\n| c |\n| --- |\n\nafter hr");
        }

        @Test
        void render_shouldLetAnUnclosedElementTakeWhatFollows() {
            assertThat(render("<p>unclosed <strong>bold<p>next")).isEqualTo("# T\n\nunclosed **bold\n\nnext**");
        }
    }

    @Nested
    class Whitespace {

        @Test
        void render_shouldDecodeEntities_andNormalizeWhitespace() {
            var markdown = render("<p>A&amp;B</p><p></p><p>   spaced   </p><p></p><p></p><p>end</p>");

            assertThat(markdown).contains("A&B").doesNotContain("   spaced   ", "\n\n\n\n");
        }

        @Test
        void render_shouldTrimEveryLineByTheUnicodeWhitespace_andCollapseRunsOfBlankLines() {
            var markdown = render("<p>\u00a0x\u00a0</p><p>&nbsp;</p><p><strong>&nbsp;</strong>y</p>\r\n\r\n<p>one\r\ntwo\rthree</p>");

            assertThat(markdown).isEqualTo("# T\n\nx\n\ny\n\none\ntwo\nthree");
        }

        @Test
        void render_shouldRenderABodyNestedFarDeeperThanTheParsersDepthLimit_withoutOverflowingTheStack() {
            var depth = 100_000;

            var markdown = render("%sdeep%s".formatted("<div>".repeat(depth), "</div>".repeat(depth)));

            assertThat(markdown).isEqualTo("# T\n\ndeep");
        }
    }
}
