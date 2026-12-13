// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;
import static java.util.stream.Collectors.joining;

/**
 * The Jira REST API: an issue has no attachments until some are attached, their content is served from the double's own origin, and
 * every comment posted is accepted and recorded; a search finds no issue until the issues it finds are given.
 */
public final class JiraRestDouble extends WireMockDouble {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMENT_PATH = "/rest/api/3/issue/([^/]+)/comment";
    private static final Pattern COMMENTS = Pattern.compile(COMMENT_PATH);
    private static final String CONTENT_PATH_PREFIX = "/rest/api/2/attachment/content/";
    private static final String SEARCH_PATH = "/rest/api/2/search/jql";
    private static final String UPLOAD_PATH = "/rest/api/3/issue/([^/]+)/attachments";
    private static final Pattern UPLOADS = Pattern.compile(UPLOAD_PATH);
    private static final Pattern FILE_NAME = Pattern.compile("filename=\"([^\"]*)\"");
    private static final int CREATED = 201;
    private static final String ITEM_INDENT = "   ";
    private static final String LINE_SEPARATOR = "\n";
    private static final String BLOCK_SEPARATOR = "\n\n";
    private static final String BOLD = "**%s**";
    private static final String ISSUE_PATH_PREFIX = "/rest/api/2/issue/";
    private static final String ISSUE_PATH = ISSUE_PATH_PREFIX + "[^/]+";
    private static final String STORY_FIELDS = "summary,description(,.+)?";
    // The priority of a described issue's answer: of two stubs of one priority the later one wins, so a seeded failure does.
    private static final int SEEDED_PRIORITY = 1;

    private final List<StubMapping> seededStubs = new CopyOnWriteArrayList<>();
    private final Map<String, List<Map<String, Object>>> attachmentsByIssue = new HashMap<>();
    private final Map<String, String> fileNamesByContentPath = new HashMap<>();
    private int attachmentCount;

    /** One comment as it reached Jira: the issue it was posted for and its text, read back as Markdown from its document. */
    public record Comment(@NotNull String issueKey, @NotNull String body) {
    }

    public JiraRestDouble() {
        this(DYNAMIC_PORT);
    }

    /** Starts the double on the port, for a stack whose services reach Jira at a fixed address. */
    public JiraRestDouble(int port) {
        super(port);
        server.stubFor(get(urlPathMatching(ISSUE_PATH)).willReturn(okJson("{\"fields\": {\"attachment\": []}}")));
        server.stubFor(post(urlPathMatching(COMMENT_PATH)).willReturn(okJson("{\"id\": \"10001\"}").withStatus(CREATED)));
        server.stubFor(post(urlPathMatching(UPLOAD_PATH)).withHeader("X-Atlassian-Token", equalTo("no-check")).willReturn(okJson("[]")));
        answerSearches(List.of());
    }

    /** Adds an attachment to the issue, listed with its size and served at a content URL on the double's origin. */
    public void attach(@NotNull String issueKey, @NotNull String fileName, @NotNull String mediaType, byte[] content) {
        var contentPath = CONTENT_PATH_PREFIX + ++attachmentCount;
        server.stubFor(get(urlPathEqualTo(contentPath)).willReturn(ok().withBody(content)));
        fileNamesByContentPath.put(contentPath, fileName);
        var attachments = attachmentsByIssue.computeIfAbsent(issueKey, _ -> new ArrayList<>());
        attachments.add(Map.of("filename", fileName, "mimeType", mediaType, "size", content.length,
                "content", "%s%s".formatted(answerBaseUrl(), contentPath)));
        server.stubFor(get(urlPathEqualTo("/rest/api/2/issue/%s".formatted(issueKey)))
                .willReturn(okJson(toJson(Map.of("key", issueKey, "fields", Map.of("attachment", attachments))))));
    }

    /** Gives the issue its ID, summary and description, which a read of these fields answers before any other answer of the issue. */
    public void describe(@NotNull String issueKey, @NotNull String id, @NotNull String summary, @NotNull String description) {
        describe(issueKey, id, summary, description, List.of());
    }

    /**
     * Gives the issue its ID, summary, description and the values of custom fields, each with its display name, which a read of the
     * summary and the description, with or without further fields, answers before any other answer of the issue.
     */
    public void describe(@NotNull String issueKey, @NotNull String id, @NotNull String summary, @NotNull String description,
                         @NotNull List<CustomFieldValue> customFields) {
        var fields = new HashMap<String, Object>(Map.of("summary", summary, "description", description));
        var names = new HashMap<String, String>(Map.of("summary", "Summary", "description", "Description"));
        for (var field : customFields) {
            fields.put(field.id(), field.value());
            names.put(field.id(), field.name());
        }
        server.stubFor(get(urlPathEqualTo("/rest/api/2/issue/%s".formatted(issueKey)))
                .withQueryParam("fields", matching(STORY_FIELDS))
                .atPriority(1)
                .willReturn(okJson(toJson(Map.of("id", id, "key", issueKey, "fields", fields, "names", names)))));
    }

    /** A custom field of an issue: its ID, its display name and its value as Jira's REST API v2 answers it ({@code null} when empty). */
    public record CustomFieldValue(@NotNull String id, @NotNull String name, @Nullable Object value) {
    }

    /** From now on every JQL search answers with these issues, in Jira's search shape, on one page. */
    public void answerSearches(@NotNull List<Map<String, Object>> issues) {
        server.stubFor(get(urlPathEqualTo(SEARCH_PATH)).willReturn(okJson(toJson(Map.of("issues", issues)))));
    }

    /** From now on a JQL search that names every one of these issue IDs answers with the issues, before any other search answer. */
    public void answerSearchesNaming(@NotNull List<Map<String, Object>> issues) {
        var namesEveryId = issues.stream().map(issue -> "(?=.*\\b%s\\b)".formatted(issue.get("id"))).collect(joining("", "(?s)", ".*"));
        server.stubFor(get(urlPathEqualTo(SEARCH_PATH)).withQueryParam("jql", matching(namesEveryId)).atPriority(1)
                .willReturn(okJson(toJson(Map.of("issues", issues)))));
    }

    /** One file as it was uploaded to an issue: the issue's key or ID, the file's name and its content. */
    public record Upload(@NotNull String issue, @NotNull String fileName, byte @NotNull [] content) {
    }

    /** Every file uploaded as an attachment, in the order they arrived. */
    public @NotNull List<Upload> uploads() {
        return requests(postRequestedFor(urlPathMatching(UPLOAD_PATH))).stream().flatMap(JiraRestDouble::uploadsOf).toList();
    }

    private static Stream<Upload> uploadsOf(LoggedRequest request) {
        var matcher = UPLOADS.matcher(request.getUrl());
        if (!matcher.matches()) {
            throw new IllegalStateException("Not an attachment upload URL: %s".formatted(request.getUrl()));
        }
        return request.getParts().stream()
                .map(part -> new Upload(matcher.group(1), fileNameOf(part.getHeader("Content-Disposition").firstValue()),
                        part.getBody().asBytes()));
    }

    private static String fileNameOf(String contentDisposition) {
        var fileName = FILE_NAME.matcher(contentDisposition);
        return fileName.find() ? fileName.group(1) : "";
    }

    /** The JQL of every search, in the order they arrived. */
    public @NotNull List<String> searchedJql() {
        return requests(getRequestedFor(urlPathEqualTo(SEARCH_PATH))).stream()
                .map(request -> request.queryParameter("jql").firstValue())
                .toList();
    }

    /** From now on every comment posted fails with the status, and is still recorded. */
    public void failComments(int status) {
        seededStubs.add(server.stubFor(post(urlPathMatching(COMMENT_PATH)).atPriority(SEEDED_PRIORITY).willReturn(aResponse()
                .withStatus(status))));
    }

    /**
     * From now on every read of the issue fails with the status and Jira's message for an issue it does not show, or by a reset
     * connection when the status is 0.
     */
    public void failIssueReads(@NotNull String issueKey, int status) {
        var answer = status == 0 ? aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)
                : aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                .withBody("{\"errorMessages\": [\"Issue does not exist or you do not have permission to see it.\"], \"errors\": {}}");
        seededStubs.add(server.stubFor(get(urlPathEqualTo("/rest/api/2/issue/%s".formatted(issueKey))).atPriority(SEEDED_PRIORITY)
                .willReturn(answer)));
    }

    /** Takes back every comment and issue read failure seeded since the double started or this was last called. */
    public void clearSeededFaults() {
        seededStubs.forEach(server::removeStub);
        seededStubs.clear();
    }

    /** The key of every issue whose summary and description were read, once per read, in the order the reads arrived. */
    public @NotNull List<String> storyReads() {
        return requests(getRequestedFor(urlPathMatching(ISSUE_PATH)).withQueryParam("fields", matching(STORY_FIELDS))).stream()
                .map(request -> request.getUrl().split("\\?", 2)[0].substring(ISSUE_PATH_PREFIX.length()))
                .toList();
    }

    /** The file names of the attachments whose content was downloaded, once per download, in the order they arrived. */
    public @NotNull List<String> downloadedFileNames() {
        return requests(getRequestedFor(urlPathMatching(CONTENT_PATH_PREFIX + "[0-9]+"))).stream()
                .map(request -> fileNamesByContentPath.get(request.getUrl()))
                .toList();
    }

    /** Every comment posted, in the order they arrived. */
    public @NotNull List<Comment> comments() {
        return requests(postRequestedFor(urlPathMatching(COMMENT_PATH))).stream().map(JiraRestDouble::commentOf).toList();
    }

    private static Comment commentOf(LoggedRequest request) {
        var matcher = COMMENTS.matcher(request.getUrl());
        if (!matcher.matches()) {
            throw new IllegalStateException("Not a comment URL: %s".formatted(request.getUrl()));
        }
        return new Comment(matcher.group(1), markdownOf(bodyOf(request).path("body")));
    }

    // The reverse of the client's conversion: blocks apart by a blank line, items behind their marker, bold between two asterisks.
    private static String markdownOf(JsonNode document) {
        var blocks = new ArrayList<String>();
        for (var block : document.path("content")) {
            blocks.add(blockOf(block, ""));
        }
        return String.join(BLOCK_SEPARATOR, blocks);
    }

    private static String blockOf(JsonNode node, String indent) {
        return switch (node.path("type").asText()) {
            case "paragraph" -> indent + inlineTextOf(node);
            case "bulletList", "orderedList" -> listOf(node, indent);
            default -> throw new IllegalStateException("Not a block of a comment: %s".formatted(node));
        };
    }

    private static String listOf(JsonNode list, String indent) {
        var isOrdered = "orderedList".equals(list.path("type").asText());
        var number = list.path("attrs").path("order").asInt(1);
        var items = new ArrayList<String>();
        for (var item : list.path("content")) {
            var parts = new ArrayList<String>();
            for (var part : item.path("content")) {
                parts.add(blockOf(part, indent + ITEM_INDENT));
            }
            var marker = isOrdered ? "%d. ".formatted(number + items.size()) : "- ";
            items.add(indent + marker + String.join(LINE_SEPARATOR, parts).substring(indent.length() + ITEM_INDENT.length()));
        }
        return String.join(LINE_SEPARATOR, items);
    }

    private static String inlineTextOf(JsonNode paragraph) {
        var text = new StringBuilder();
        for (var node : paragraph.path("content")) {
            switch (node.path("type").asText()) {
                case "hardBreak" -> text.append(LINE_SEPARATOR);
                case "text" -> text.append(textOf(node));
                default -> throw new IllegalStateException("Not an inline node of a comment: %s".formatted(node));
            }
        }
        return text.toString();
    }

    private static String textOf(JsonNode textNode) {
        var text = textNode.path("text").asText();
        return textNode.path("marks").isEmpty() ? text : BOLD.formatted(text);
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write the double's answer as JSON", e);
        }
    }
}
