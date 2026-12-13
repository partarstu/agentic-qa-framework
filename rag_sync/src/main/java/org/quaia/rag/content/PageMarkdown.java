// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.content;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.nCopies;
import static java.util.stream.Collectors.joining;
import static org.quaia.rag.content.UnicodeWhitespace.collapseBlankLineRuns;
import static org.quaia.rag.content.UnicodeWhitespace.isBlank;
import static org.quaia.rag.content.UnicodeWhitespace.strip;

/**
 * Converts a Confluence storage-format page body into Markdown below the page title: headings, paragraphs, lists, tables, code, the bodies
 * of container macros, link texts and file references are kept, navigation macros, macro parameters, placeholders and task lists dropped.
 */
public final class PageMarkdown {
    private static final Logger LOG = LoggerFactory.getLogger(PageMarkdown.class);
    // The indentation and the blank lines of code and nested lists travel as private-use characters until every line has been trimmed.
    private static final char INDENT = '\uE000';
    private static final String BLANK_LINE = "\uE001";
    private static final int TAB_WIDTH = 4;
    private static final String NESTED_LINE_INDENT = String.valueOf(INDENT).repeat(TAB_WIDTH);
    private static final int MAX_HEADING_LEVEL = 6;
    private static final String TABLE_SEPARATOR = "---";
    private static final List<String> LINK_BODIES = List.of("ac:link-body", "ac:plain-text-link-body");
    private static final Pattern URL_PATH = Pattern.compile("^(?:([A-Za-z][A-Za-z0-9+.-]*):)?(?://[^/?#]*)?([^?#]*)");
    // A URL parser drops tabs and line breaks anywhere, and control characters and spaces before the URL.
    private static final Pattern URL_NOISE = Pattern.compile("[\\t\\r\\n]|^[\\x00-\\x20]+");
    // The schemes whose last path segment carries ';' parameters, which are no part of the file name.
    private static final Set<String> SCHEMES_WITH_PARAMETERS = Set.of("", "ftp", "hdl", "prospero", "http", "imap", "https", "shttp",
            "rtsp", "rtsps", "rtspu", "sip", "sips", "mms", "sftp", "tel");

    private PageMarkdown() {
    }

    /** Returns the body as {@code # <page title>} followed by its Markdown, or an empty text when the body renders to nothing. */
    public static @NotNull String render(@NotNull String body, @NotNull String pageTitle) {
        var markdown = normalizeWhitespace(renderChildren(Jsoup.parse(body, "", Parser.xmlParser())));
        return markdown.isEmpty() ? "" : "# %s\n\n%s".formatted(pageTitle, markdown);
    }

    private static String renderChildren(Node node) {
        var rendered = new StringBuilder();
        for (var child : node.childNodes()) {
            rendered.append(renderNode(child));
        }
        return rendered.toString();
    }

    // A CDATA section is a text node too, so its text is kept as written.
    private static String renderNode(Node node) {
        return switch (node) {
            case TextNode text -> text.getWholeText();
            case Element element -> renderElement(element);
            default -> "";
        };
    }

    // The XML parser nests what follows an unclosed void element (<br>) inside it, so such an element renders its children after itself.
    private static String renderElement(Element element) {
        var name = element.normalName();
        return switch (name) {
            case "h1", "h2", "h3", "h4", "h5", "h6" -> heading(strippedChildren(element), name.charAt(1) - '0');
            case "p" -> block(strippedChildren(element));
            case "br" -> "\n%s".formatted(renderChildren(element));
            case "strong", "b" -> enclosed(strippedChildren(element), "**");
            case "em", "i" -> enclosed(strippedChildren(element), "*");
            case "code" -> enclosed(verbatim(element), "`");
            case "pre" -> preformatted(element);
            case "time" -> element.attr("datetime");
            case "a" -> strippedChildren(element);
            case "ul" -> list(element, false);
            case "ol" -> list(element, true);
            case "table" -> table(element);
            case "ac:structured-macro" -> macro(element);
            case "ac:image", "ri:attachment" -> image(element);
            case "ac:link" -> link(element);
            case "ac:layout-cell" -> quote(renderChildren(element));
            case "ac:placeholder", "ac:task-list", "ac:parameter" -> "";
            default -> renderChildren(element);
        };
    }

    private static String heading(String text, int level) {
        return text.isEmpty() ? "" : "\n\n%s %s\n\n".formatted("#".repeat(Math.min(level + 1, MAX_HEADING_LEVEL)), text);
    }

    private static String block(String text) {
        return text.isEmpty() ? "" : "\n\n%s\n\n".formatted(text);
    }

    private static String enclosed(String text, String marker) {
        return text.isEmpty() ? "" : "%s%s%s".formatted(marker, text, marker);
    }

    private static String strippedChildren(Element element) {
        return strip(renderChildren(element));
    }

    private static String verbatim(Element element) {
        return element.nodeStream(TextNode.class).map(TextNode::getWholeText).collect(joining());
    }

    private static String preformatted(Element element) {
        var text = protectWhitespace(verbatim(element));
        return isBlank(text) ? "" : "\n\n```\n%s\n```\n\n".formatted(text);
    }

    private static String list(Element list, boolean ordered) {
        var lines = new ArrayList<String>();
        var items = topLevel(list, "li");
        for (int index = 0; index < items.size(); index++) {
            var rendered = strippedChildren(items.get(index));
            if (rendered.isEmpty()) {
                continue;
            }
            var marker = ordered ? "%d. ".formatted(index + 1) : "- ";
            lines.add("%s%s".formatted(marker, indentContinuationLines(rendered.replace("\n\n", "\n"))));
        }
        return block(String.join("\n", lines));
    }

    private static String indentContinuationLines(String text) {
        var lines = text.split("\n", -1);
        var indented = new StringBuilder(lines[0]);
        for (int index = 1; index < lines.length; index++) {
            indented.append('\n').append(NESTED_LINE_INDENT).append(lines[index]);
        }
        return indented.toString();
    }

    // The header cells of a row come before its data cells, and the first row is the table's header.
    private static String table(Element table) {
        var rows = new ArrayList<List<String>>();
        for (var row : topLevel(table, "tr")) {
            var cells = new ArrayList<>(topLevel(row, "th"));
            cells.addAll(topLevel(row, "td"));
            if (!cells.isEmpty()) {
                rows.add(cells.stream().map(cell -> strippedChildren(cell).replace("\n", " ")).toList());
            }
        }
        if (rows.isEmpty()) {
            return "";
        }
        int width = rows.stream().mapToInt(List::size).max().orElseThrow();
        var lines = new ArrayList<String>();
        lines.add(tableRow(rows.getFirst(), width));
        lines.add(tableRow(nCopies(width, TABLE_SEPARATOR), width));
        for (var row : rows.subList(1, rows.size())) {
            lines.add(tableRow(row, width));
        }
        return block(String.join("\n", lines));
    }

    private static String tableRow(List<String> cells, int width) {
        var padded = new ArrayList<>(cells);
        while (padded.size() < width) {
            padded.add("");
        }
        return "| %s |".formatted(String.join(" | ", padded));
    }

    private static List<Element> topLevel(Element container, String name) {
        var found = new ArrayList<Element>();
        collectTopLevel(container, name, found);
        return found;
    }

    private static void collectTopLevel(Element parent, String name, List<Element> found) {
        for (var child : parent.children()) {
            if (child.normalName().equals(name)) {
                found.add(child);
            } else {
                collectTopLevel(child, name, found);
            }
        }
    }

    private static String macro(Element macro) {
        var name = macro.attr("ac:name").toLowerCase(Locale.ROOT);
        var richBody = firstDescendant(macro, "ac:rich-text-body").orElse(null);
        var parameters = parameters(macro, richBody);
        return switch (MacroKind.of(name)) {
            case NAVIGATION -> "";
            case STATUS -> strip(parameterText(parameters.get("title")));
            case DATE -> parameters.isEmpty() ? "" : strip(parameterText(parameters.values().iterator().next()));
            case FILE -> block(strippedContent(parameters.get("name")));
            case CONTAINER -> containerBox(strippedContent(parameters.get("title")), strippedContent(richBody));
            case CODE -> codeBlock(macro, parameterText(parameters.get("language")));
            case OTHER -> otherMacro(name, macro, richBody);
        };
    }

    // The parameters inside the macro's rich-text body belong to the macros nested there, never to this one.
    private static Map<String, Element> parameters(Element macro, @Nullable Element richBody) {
        var parameters = new LinkedHashMap<String, Element>();
        collectParameters(macro, richBody, parameters);
        return parameters;
    }

    private static void collectParameters(Element parent, @Nullable Element richBody, Map<String, Element> parameters) {
        for (var child : parent.children()) {
            if (child == richBody) {
                continue;
            }
            if (child.normalName().equals("ac:parameter") && child.hasAttr("ac:name")) {
                parameters.put(child.attr("ac:name"), child);
            } else {
                collectParameters(child, richBody, parameters);
            }
        }
    }

    private static String parameterText(@Nullable Element parameter) {
        return parameter == null ? "" : verbatim(parameter);
    }

    private static String strippedContent(@Nullable Element element) {
        return element == null ? "" : strippedChildren(element);
    }

    private static String containerBox(String title, String body) {
        return quote(Stream.of(title, body).filter(part -> !part.isEmpty()).collect(joining("\n\n")));
    }

    // The language is a named parameter in the current storage format and the default parameter in the older one.
    private static String codeBlock(Element macro, String languageParameter) {
        var language = languageParameter.isEmpty()
                ? firstDescendant(macro, "ac:default-parameter").map(PageMarkdown::verbatim).orElse("")
                : languageParameter;
        return firstDescendant(macro, "ac:plain-text-body")
                .map(body -> "\n\n```%s\n%s\n```\n\n".formatted(strip(language), protectWhitespace(verbatim(body))))
                .orElse("");
    }

    private static String otherMacro(String name, Element macro, @Nullable Element richBody) {
        if (richBody != null && richBody.childNodeSize() > 0) {
            return block(strippedChildren(richBody));
        }
        var plainBody = firstDescendant(macro, "ac:plain-text-body");
        if (plainBody.isPresent()) {
            var text = protectWhitespace(verbatim(plainBody.get()));
            return isBlank(text) ? "" : block(text);
        }
        LOG.debug("Dropping unknown macro '{}' without a content body.", name);
        return "";
    }

    private static String image(Element element) {
        var fileName = element.attr("ri:filename");
        if (fileName.isEmpty()) {
            fileName = descendantAttribute(element, "ri:filename");
        }
        if (fileName.isEmpty()) {
            fileName = element.attr("ac:default-parameter");
        }
        if (fileName.isEmpty()) {
            fileName = urlFileName(descendantAttribute(element, "ri:value"));
        }
        return fileName.isEmpty() ? "" : "[image: %s]".formatted(fileName);
    }

    private static String link(Element link) {
        for (var bodyName : LINK_BODIES) {
            var body = firstDescendant(link, bodyName);
            if (body.isPresent()) {
                return renderChildren(body.get());
            }
        }
        var fileName = descendantAttribute(link, "ri:filename");
        return fileName.isEmpty() ? descendantAttribute(link, "ri:content-title") : "[image: %s]".formatted(fileName);
    }

    private static Optional<Element> firstDescendant(Element root, String name) {
        return root.getAllElements().stream().skip(1).filter(element -> element.normalName().equals(name)).findFirst();
    }

    private static String descendantAttribute(Element root, String attribute) {
        return root.getAllElements().stream().skip(1)
                .filter(element -> element.hasAttr(attribute))
                .findFirst()
                .map(element -> element.attr(attribute))
                .orElse("");
    }

    // An image from a URL is named by the decoded last segment of the URL's path, or by the whole URL when that segment is empty.
    private static String urlFileName(String url) {
        if (url.isEmpty()) {
            return "";
        }
        var matcher = URL_PATH.matcher(URL_NOISE.matcher(url).replaceAll(""));
        if (!matcher.lookingAt()) {
            return url;
        }
        var scheme = Objects.toString(matcher.group(1), "").toLowerCase(Locale.ROOT);
        var path = matcher.group(2);
        var segment = path.substring(path.lastIndexOf('/') + 1);
        int parametersStart = segment.indexOf(';');
        if (parametersStart >= 0 && SCHEMES_WITH_PARAMETERS.contains(scheme)) {
            segment = segment.substring(0, parametersStart);
        }
        var fileName = percentDecoded(segment);
        return fileName.isEmpty() ? url : fileName;
    }

    // Unlike URLDecoder, a '+' stays a '+' and a '%' without two hex digits stays as it is.
    private static String percentDecoded(String text) {
        var bytes = new ByteArrayOutputStream();
        int index = 0;
        while (index < text.length()) {
            if (text.charAt(index) == '%' && isHexPair(text, index + 1)) {
                bytes.write(HexFormat.fromHexDigits(text, index + 1, index + 3));
                index += 3;
            } else {
                int codePoint = text.codePointAt(index);
                bytes.writeBytes(Character.toString(codePoint).getBytes(UTF_8));
                index += Character.charCount(codePoint);
            }
        }
        return bytes.toString(UTF_8);
    }

    private static boolean isHexPair(String text, int start) {
        return start + 1 < text.length() && HexFormat.isHexDigit(text.charAt(start)) && HexFormat.isHexDigit(text.charAt(start + 1));
    }

    private static String quote(String text) {
        var content = collapseBlankLineRuns(strip(text));
        if (content.isEmpty()) {
            return "";
        }
        var quotedLines = Arrays.stream(content.split("\n", -1)).map(line -> isBlank(line) ? ">" : "> %s".formatted(line));
        return block(quotedLines.collect(joining("\n")));
    }

    // Verbatim text keeps its indentation (a tab as four spaces) and its inner blank lines through the trimming of every other line.
    private static String protectWhitespace(String text) {
        var lines = new ArrayList<String>();
        for (var line : trimNewlines(text.replace("\r\n", "\n")).split("\n", -1)) {
            if (isBlank(line)) {
                lines.add(BLANK_LINE);
                continue;
            }
            int contentStart = 0;
            while (contentStart < line.length() && (line.charAt(contentStart) == ' ' || line.charAt(contentStart) == '\t')) {
                contentStart++;
            }
            var indent = line.substring(0, contentStart).replace("\t", " ".repeat(TAB_WIDTH));
            var content = UnicodeWhitespace.stripTrailing(line.substring(contentStart));
            lines.add("%s%s".formatted(String.valueOf(INDENT).repeat(indent.length()), content));
        }
        return String.join("\n", lines);
    }

    private static String trimNewlines(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == '\n') {
            start++;
        }
        while (end > start && text.charAt(end - 1) == '\n') {
            end--;
        }
        return text.substring(start, end);
    }

    private static String normalizeWhitespace(String text) {
        var lines = new ArrayList<String>();
        for (var rawLine : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            var line = strip(rawLine);
            if (!line.isEmpty() || (!lines.isEmpty() && !lines.getLast().isEmpty())) {
                lines.add(line);
            }
        }
        return strip(String.join("\n", lines)).replace(INDENT, ' ').replace(BLANK_LINE, "");
    }

    private enum MacroKind {
        NAVIGATION(Set.of("toc", "table-of-contents", "children", "page-tree", "pagetree", "attachments", "jiraissues", "jira",
                "recently-updated", "recentlyupdated", "listlabels", "contentbylabel", "blog-posts", "spacejump", "spaceslist", "nav",
                "navigation", "tasklist", "action", "spaces", "navmap")),
        STATUS(Set.of("status")),
        DATE(Set.of("date")),
        FILE(Set.of("view-file", "viewpdf", "viewdoc", "viewxls", "viewppt")),
        CONTAINER(Set.of("panel", "info", "note", "warning", "tip", "expand", "section", "column", "layout")),
        CODE(Set.of("code")),
        OTHER(Set.of());

        private final Set<String> names;

        MacroKind(Set<String> names) {
            this.names = names;
        }

        static MacroKind of(String name) {
            return Arrays.stream(values()).filter(kind -> kind.names.contains(name)).findFirst().orElse(OTHER);
        }
    }
}
