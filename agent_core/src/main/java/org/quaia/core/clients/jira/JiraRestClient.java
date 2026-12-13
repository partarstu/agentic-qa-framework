// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.jira;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import io.javalin.http.ContentType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.dto.DocumentConversionCall.MarkdownAnswer;
import org.quaia.core.dto.DocumentConversionCall.Sheet;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.HttpCalls;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.conversion.OfficeFormat;
import org.quaia.core.utils.MarkdownBlocks;
import org.quaia.core.utils.MarkdownBlocks.Block;
import org.quaia.core.utils.MarkdownBlocks.Block.ItemList;
import org.quaia.core.utils.MarkdownBlocks.Block.Paragraph;
import org.quaia.core.utils.MarkdownBlocks.Item;
import org.quaia.core.utils.ModelContents;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static io.javalin.http.Header.ACCEPT;
import static io.javalin.http.Header.AUTHORIZATION;
import static io.javalin.http.Header.CONTENT_TYPE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.clients.HttpCalls.basicAuthorization;
import static org.quaia.core.clients.HttpCalls.formEncoded;
import static org.quaia.core.clients.HttpCalls.isSameOrigin;
import static org.quaia.core.clients.HttpCalls.pathSegment;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.putJson;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.core.utils.CommonUtils.isBlank;

/**
 * The Jira REST API as the agents use it: the attachments of an issue as model content, issues, comments, labels, links and
 * transitions. The credentials of {@code JIRA_URL} are sent to that origin only, whatever URL a response names.
 */
public final class JiraRestClient {
    private static final Logger LOG = LoggerFactory.getLogger(JiraRestClient.class);
    private static final HttpCallPolicy SINGLE_ATTEMPT_POLICY = HttpCallPolicy.noRetries("Jira API");
    // A read is repeated after any transport failure, e.g. a pooled connection the network reset while it was idle.
    private static final HttpCallPolicy READ_POLICY = new HttpCallPolicy("Jira API", new RetryPolicy(2, 500, 0, 2, 2_000, 0), Set.of(),
            false, true);
    /** A comment sent at most three times, again only after Jira answered that it is busy or unavailable, after its Retry-After. */
    public static final HttpCallPolicy COMMENT_RETRY_POLICY = HttpCallPolicy.onlyAfterStatuses("Jira API",
            new RetryPolicy(2, 1_000, 0, 2, 30_000, 0), Set.of(429, 503));
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern ISSUE_KEY = Pattern.compile("[A-Z][A-Z0-9_]*-\\p{Nd}+");
    private static final Pattern UNSAFE_FILE_NAME_CHARACTERS = Pattern.compile("[\\p{Cntrl}\"]");
    private static final String ATLASSIAN_TOKEN_HEADER = "X-Atlassian-Token";
    private static final String NO_CHECK = "no-check";
    private static final int MAX_KEY_LENGTH_IN_MESSAGE = 50;
    private static final int NOT_FOUND = 404;
    private static final String MISSING_SETTINGS = "Jira configuration is missing (JIRA_URL, JIRA_USERNAME, or JIRA_API_TOKEN).";
    private static final String TEXT_MEDIA_TYPE = "text/plain";
    private static final String PDF_MEDIA_TYPE = "application/pdf";
    private static final String WORKBOOK_SHEET_COUNT = "The workbook has %d worksheet(s), of which the first %d are shown.";
    private static final String NAME = "name";
    private static final String TEXT_FIELDS = "summary,description";
    private static final String ID = "id";
    private static final String RICH_TEXT_FIELD_TYPE = ":textarea";
    private static final int MAX_ARRAY_LENGTH = Integer.MAX_VALUE - 8;
    private static final int SEARCH_PAGE_SIZE = 100;
    static final RetryPolicy SEARCH_RETRY_POLICY = new RetryPolicy(3, 20_000, 0, 2, 60_000, 0);
    private static final Set<Integer> SEARCH_RETRYABLE_STATUS_CODES = Set.of(429, 503);

    /** The media types of the attachments a model is given. */
    static final Set<String> SUPPORTED_MEDIA_TYPES = Set.of(
            "image/png", "image/jpeg", "image/gif", "image/webp",
            PDF_MEDIA_TYPE, TEXT_MEDIA_TYPE, ContentType.JSON,
            "audio/mpeg", "audio/wav", "audio/flac", "audio/ogg", "audio/aac", "audio/aiff",
            "video/mp4", "video/webm", "video/quicktime", "video/x-matroska", "video/x-flv", "video/mpeg", "video/x-ms-wmv",
            "video/3gpp");
    // A model reads these as plain text, although no model takes them under their own type.
    private static final Map<String, String> TEXT_EQUIVALENT_MEDIA_TYPES = Map.of(ContentType.JSON, TEXT_MEDIA_TYPE);

    private final JiraSettings jiraSettings;
    private final DocumentConversionClient documentConversion;
    private final HttpCallPolicy searchPolicy;

    public JiraRestClient(@NotNull JiraSettings jiraSettings, @NotNull DocumentConversionClient documentConversion) {
        this(jiraSettings, documentConversion, SEARCH_RETRY_POLICY);
    }

    JiraRestClient(@NotNull JiraSettings jiraSettings, @NotNull DocumentConversionClient documentConversion,
                   @NotNull RetryPolicy searchRetryPolicy) {
        this.jiraSettings = jiraSettings;
        this.documentConversion = documentConversion;
        this.searchPolicy = new HttpCallPolicy("Jira search", searchRetryPolicy, SEARCH_RETRYABLE_STATUS_CODES, true, true);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SearchPage(@Nullable List<JsonNode> issues, @Nullable String nextPageToken) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ListedIssue(@Nullable ListedFields fields) {
        List<ListedAttachment> attachments() {
            return fields == null || fields.attachment() == null ? List.of() : fields.attachment();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ListedFields(@Nullable List<ListedAttachment> attachment) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ListedAttachment(@NotNull String filename, @Nullable String mimeType, @Nullable String content, long size) {
        ListedAttachment {
            filename = requireNonNullElse(filename, "");
        }
    }

    /** An issue Jira created, by its ID and key. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record IssueReference(@NotNull String id, @NotNull String key) {
    }

    /**
     * The text of an issue as REST v2 gives it, the description in Jira's wiki markup, with the configured additional fields that have a
     * value, in the configured order.
     */
    public record IssueText(@NotNull String id, @NotNull String key, @NotNull String summary, @NotNull String description,
                            @NotNull List<FieldText> additionalFields) {

        public IssueText {
            additionalFields = List.copyOf(additionalFields);
        }

        public IssueText(@NotNull String id, @NotNull String key, @NotNull String summary, @NotNull String description) {
            this(id, key, summary, description, List.of());
        }

        /** The summary, the description and each additional field after its name, separated by blank lines; blank parts are left out. */
        public @NotNull String content() {
            var parts = new ArrayList<String>(additionalFields.size() + 2);
            parts.add(summary);
            parts.add(description);
            additionalFields.forEach(field -> parts.add("%s:\n%s".formatted(field.name(), field.value())));
            return parts.stream().filter(part -> !part.isBlank()).collect(joining("\n\n"));
        }
    }

    /** The value of an issue field as text, after the field's display name. */
    public record FieldText(@NotNull String name, @NotNull String value) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ReadIssue(@Nullable String id, @Nullable String key, @Nullable JsonNode fields, @Nullable JsonNode names) {
    }

    /** Who chose an issue key, which decides how it is checked before it becomes part of a URL. */
    public enum IssueKeySource {
        /** A model, which can correct a key that is no Jira issue key. */
        MODEL,
        /** The caller, e.g. from an answer of Jira; the key only has to be a single URL path segment. */
        CALLER
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CreatedIssues(@Nullable List<IssueReference> issues) {
        CreatedIssues {
            issues = requireNonNullElse(issues, List.of());
        }
    }

    // A text node must not be empty in the Atlassian Document Format, so an empty text becomes an empty paragraph.
    @JsonInclude(NON_NULL)
    private record AdfNode(@NotNull String type, @Nullable Integer version, @Nullable Map<String, Integer> attrs, @Nullable String text,
                           @Nullable List<Mark> marks, @Nullable List<AdfNode> content) {
        private static final List<Mark> STRONG = List.of(new Mark("strong"));
        private static final AdfNode HARD_BREAK = new AdfNode("hardBreak", null, null, null, null, null);

        static AdfNode paragraphDocument(String text) {
            return document(List.of(paragraph(text.isEmpty() ? List.of() : List.of(text(text, null)))));
        }

        /** The text as one paragraph whose lines are separated by line breaks, without any formatting. */
        static AdfNode linesDocument(String text) {
            var content = new ArrayList<AdfNode>();
            for (var line : text.lines().toList()) {
                if (!content.isEmpty()) {
                    content.add(HARD_BREAK);
                }
                if (!line.isEmpty()) {
                    content.add(text(line, null));
                }
            }
            return document(List.of(paragraph(List.copyOf(content))));
        }

        /** The Markdown text as a document of the blocks {@link MarkdownBlocks} reads. */
        static AdfNode markdownDocument(String markdown) {
            var content = MarkdownBlocks.parse(markdown).stream().map(AdfNode::blockNode).toList();
            return document(content.isEmpty() ? List.of(paragraph(List.of())) : content);
        }

        private static AdfNode blockNode(Block block) {
            return switch (block) {
                case Paragraph(var lines) -> paragraphOfLines(lines);
                case ItemList list -> listNode(list);
            };
        }

        private static AdfNode listNode(ItemList list) {
            var attributes = list.ordered() && list.start() != 1 ? Map.of("order", list.start()) : null;
            var items = list.items().stream().map(AdfNode::itemNode).toList();
            return new AdfNode(list.ordered() ? "orderedList" : "bulletList", null, attributes, null, null, items);
        }

        private static AdfNode itemNode(Item item) {
            var content = new ArrayList<AdfNode>();
            content.add(paragraphOfLines(item.lines()));
            item.lists().forEach(nested -> content.add(listNode(nested)));
            return new AdfNode("listItem", null, null, null, null, List.copyOf(content));
        }

        private static AdfNode document(List<AdfNode> content) {
            return new AdfNode("doc", 1, null, null, null, content);
        }

        private static AdfNode paragraph(List<AdfNode> content) {
            return new AdfNode("paragraph", null, null, null, null, content);
        }

        private static AdfNode text(String text, @Nullable List<Mark> marks) {
            return new AdfNode("text", null, null, text, marks, null);
        }

        private static AdfNode paragraphOfLines(List<String> lines) {
            var content = new ArrayList<AdfNode>();
            for (var line : lines) {
                if (!content.isEmpty()) {
                    content.add(HARD_BREAK);
                }
                MarkdownBlocks.spans(line).forEach(span -> content.add(text(span.text(), span.bold() ? STRONG : null)));
            }
            return paragraph(List.copyOf(content));
        }

        private record Mark(@NotNull String type) {
        }
    }

    private record BulkCreation(@NotNull List<IssueCreation> issueUpdates) {
    }

    private record IssueCreation(@NotNull Map<String, Object> fields) {
    }

    private record Named(@NotNull String name) {
    }

    private record KeyReference(@NotNull String key) {
    }

    private record IdReference(@NotNull String id) {
    }

    private record IssueLinkCreation(@NotNull Named type, @NotNull KeyReference inwardIssue, @NotNull IdReference outwardIssue) {
    }

    private record AdfComment(@NotNull AdfNode body) {
    }

    private record LabelsUpdate(@NotNull LabelOperations update) {
    }

    private record LabelOperations(@NotNull List<LabelAddition> labels) {
    }

    private record LabelAddition(@NotNull String add) {
    }

    private record TransitionRequest(@NotNull TransitionId transition) {
    }

    private record TransitionId(@NotNull JsonNode id) {
    }

    private record Connection(@NotNull URI baseUrl, @NotNull String baseUrlText, @NotNull String authorization) {
        @Override
        public @NotNull String toString() {
            return "Connection[baseUrl=%s]".formatted(baseUrlText);
        }
    }

    /**
     * Downloads the attachments of the issue a model may read, by file name in the order Jira lists them, an office document or
     * presentation converted to a PDF and a workbook to Markdown by the document conversion service: an attachment whose file stem
     * ends with the skip postfix, whose media type no model takes, whose size exceeds the limit, whose content is not on the
     * {@code JIRA_URL} origin or whose conversion is unavailable or failed is left out and logged.
     *
     * @throws ToolExecutionException if the key is no Jira issue key, which the model can correct
     * @throws IllegalStateException  if the Jira settings are missing
     * @throws HttpCallException      if Jira did not list the attachments, or a download failed or stalled
     */
    public @NotNull SequencedMap<String, Content> attachments(@NotNull String issueKey) {
        requireIssueKey(issueKey);
        var connection = connection();
        var issue = readJson(readIssue(connection, "2", issueKey, "attachment", REQUEST_TIMEOUT, READ_POLICY), ListedIssue.class);
        var attachments = new LinkedHashMap<String, Content>();
        for (var attachment : issue.attachments()) {
            modelContentOf(attachment, connection).ifPresent(content -> attachments.put(attachment.filename(), content));
        }
        LOG.info("Downloaded {} attachment(s) of {} over REST.", attachments.size(), issueKey);
        return Collections.unmodifiableSequencedMap(attachments);
    }

    /**
     * Reads the ID, summary and description of the issue and the values of the configured additional fields, each after its display
     * name; a field without a value is left out.
     *
     * @throws ToolExecutionException if the key is no Jira issue key, which the model can correct
     * @throws IllegalStateException  if the Jira settings are missing, or Jira answered without the issue's ID or key
     * @throws HttpCallException      if Jira did not answer within the timeout or with an error
     */
    public @NotNull IssueText issue(@NotNull String issueKey) {
        requireIssueKey(issueKey);
        var additionalFieldIds = jiraSettings.additionalFieldIds();
        var query = additionalFieldIds.isEmpty()
                ? TEXT_FIELDS
                : "%s,%s&expand=names".formatted(TEXT_FIELDS, String.join(",", additionalFieldIds));
        var issue = readJson(readIssue(connection(), "2", issueKey, query, REQUEST_TIMEOUT, READ_POLICY), ReadIssue.class);
        if (isBlank(issue.id()) || isBlank(issue.key())) {
            throw new IllegalStateException("Jira answered without the ID or the key of issue %s".formatted(issueKey));
        }
        var fields = requireNonNullElse(issue.fields(), MissingNode.getInstance());
        var names = requireNonNullElse(issue.names(), MissingNode.getInstance());
        var additionalFields = additionalFieldIds.stream()
                .map(fieldId -> new FieldText(names.path(fieldId).asText(fieldId), fieldText(fields.path(fieldId))))
                .filter(field -> !field.value().isBlank())
                .toList();
        LOG.info("Read the text of {} with {} additional field(s) over REST.", issueKey, additionalFields.size());
        return new IssueText(issue.id(), issue.key(), fieldText(fields.path("summary")), fieldText(fields.path("description")),
                additionalFields);
    }

    // Jira's v2 answer gives text and numbers as such, an option or a user as an object named by its value or name, a list as an array.
    private static String fieldText(JsonNode value) {
        if (value.isArray()) {
            return StreamSupport.stream(value.spliterator(), false).map(JiraRestClient::fieldText).filter(text -> !text.isBlank())
                    .collect(joining(", "));
        }
        if (value.isObject()) {
            return Stream.of("value", NAME, "displayName").map(value::path).filter(node -> node.isValueNode() && !node.isNull()).findFirst()
                    .map(JsonNode::asText).orElseGet(value::toString);
        }
        return value.isValueNode() && !value.isNull() ? value.asText() : "";
    }

    /**
     * Posts the Markdown text as a comment on the issue, in the Atlassian Document Format.
     *
     * @throws ToolExecutionException   if a key the model chose is no Jira issue key, which the model can correct
     * @throws IllegalArgumentException if a key the caller gave is no single URL path segment
     * @throws IllegalStateException    if the Jira settings are missing or Jira answered without the created comment
     * @throws HttpCallException        if Jira did not accept the comment
     */
    public void addComment(@NotNull String issueKey, @NotNull IssueKeySource keySource, @NotNull String comment) {
        addComment(issueKey, keySource, comment, SINGLE_ATTEMPT_POLICY);
    }

    /**
     * Posts the comment as {@link #addComment(String, IssueKeySource, String)} does, sending it again under the policy, e.g.
     * {@link #COMMENT_RETRY_POLICY}.
     */
    public void addComment(@NotNull String issueKey, @NotNull IssueKeySource keySource, @NotNull String comment,
                           @NotNull HttpCallPolicy policy) {
        if (keySource == IssueKeySource.MODEL) {
            requireIssueKey(issueKey);
        }
        var path = "issue/%s/comment".formatted(pathSegment(issueKey));
        var request = postJson(v3Request(path, REQUEST_TIMEOUT), new AdfComment(AdfNode.markdownDocument(comment))).build();
        var answer = send(request, policy).body();
        if (isBlank(answer) || !readJson(answer, JsonNode.class).hasNonNull("id")) {
            throw new IllegalStateException("Couldn't create a comment for Jira issue %s".formatted(issueKey));
        }
        LOG.info("Added comment to {}.", issueKey);
    }

    /**
     * Uploads the files to the issue as its attachments, in one request.
     *
     * @throws ToolExecutionException if the key, which a model chose, is no Jira issue key, which the model can correct
     * @throws IllegalStateException  if the Jira settings are missing
     * @throws HttpCallException      if Jira did not answer within the timeout or with an error
     */
    public void addAttachments(@NotNull String issueKey, @NotNull List<FileArtifact> files, @NotNull Duration timeout) {
        requireIssueKey(issueKey);
        var boundary = "quaia-%s".formatted(UUID.randomUUID());
        var request = v3Request("issue/%s/attachments".formatted(pathSegment(issueKey)), timeout)
                .header(ATLASSIAN_TOKEN_HEADER, NO_CHECK)
                .header(CONTENT_TYPE, "multipart/form-data; boundary=%s".formatted(boundary))
                .POST(BodyPublishers.ofByteArray(multipartBody(boundary, files)));
        sendV3(request);
        LOG.info("Attached {} file(s) to {}.", files.size(), issueKey);
    }

    // A file name ends its quoted header parameter, so quotes and line breaks in it are replaced.
    private static byte[] multipartBody(String boundary, List<FileArtifact> files) {
        var body = new ByteArrayOutputStream();
        for (var file : files) {
            var fileName = UNSAFE_FILE_NAME_CHARACTERS.matcher(file.name()).replaceAll("_");
            body.writeBytes("--%s\r\nContent-Disposition: form-data; name=\"file\"; filename=\"%s\"\r\nContent-Type: %s\r\n\r\n"
                    .formatted(boundary, fileName, file.mediaType()).getBytes(UTF_8));
            body.writeBytes(file.content());
            body.writeBytes("\r\n".getBytes(UTF_8));
        }
        body.writeBytes("--%s--\r\n".formatted(boundary).getBytes(UTF_8));
        return body.toByteArray();
    }

    /**
     * The links of the issue to other issues, as Jira describes them.
     *
     * @throws IllegalArgumentException if the key is no single URL path segment
     * @throws IllegalStateException    if the Jira settings are missing
     * @throws HttpCallException        if Jira did not answer within the timeout or with an error
     */
    public @NotNull List<JsonNode> issueLinks(@NotNull String issueKey, @NotNull Duration timeout) {
        var connection = connection();
        var linksAnswer = readIssue(connection, "3", pathSegment(issueKey), "issuelinks", timeout, SINGLE_ATTEMPT_POLICY);
        var issueLinks = readJson(linksAnswer, JsonNode.class)
                .path("fields").path("issuelinks");
        return StreamSupport.stream(issueLinks.spliterator(), false).toList();
    }

    /**
     * Creates an issue of the type in the project through the bulk endpoint, with the description as one paragraph, and returns the
     * created issue, or nothing when Jira created none.
     *
     * @throws IllegalStateException if the Jira settings are missing
     * @throws HttpCallException     if Jira did not answer within the timeout or with an error
     */
    public @NotNull Optional<IssueReference> createIssue(@NotNull String projectKey, @NotNull String issueType, @NotNull String summary,
                                                         @NotNull String description, @NotNull Duration timeout) {
        return createIssue(projectKey, issueType, summary, description, Map.of(), timeout);
    }

    /**
     * Creates an issue as {@link #createIssue(String, String, String, String, Duration)} does, with these text fields set as well, each
     * line of a text on its own line.
     *
     * @throws IllegalStateException if the Jira settings are missing
     * @throws HttpCallException     if Jira did not answer within the timeout or with an error
     */
    public @NotNull Optional<IssueReference> createIssue(@NotNull String projectKey, @NotNull String issueType, @NotNull String summary,
                                                         @NotNull String description, @NotNull Map<FieldDefinition, String> textFields,
                                                         @NotNull Duration timeout) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("summary", summary);
        fields.put("description", AdfNode.paragraphDocument(description));
        fields.put("issuetype", new Named(issueType));
        fields.put("project", new KeyReference(projectKey));
        textFields.forEach((field, text) -> fields.put(field.id(), field.isRichText() ? AdfNode.linesDocument(text) : text));
        var body = new BulkCreation(List.of(new IssueCreation(fields)));
        var answer = readJson(sendV3(postJson(v3Request("issue/bulk", timeout), body)), CreatedIssues.class);
        return answer.issues().stream().findFirst();
    }

    /**
     * The field of that ID or name among the fields Jira lists, the ID taking precedence; empty when Jira has none.
     *
     * @throws IllegalStateException if the Jira settings are missing
     * @throws HttpCallException     if Jira did not answer within the timeout or with an error
     */
    public @NotNull Optional<FieldDefinition> field(@NotNull String idOrName, @NotNull Duration timeout) {
        var fields = readJson(send(v3Request("field", timeout).GET().build(), READ_POLICY).body(), JsonNode.class);
        var listed = StreamSupport.stream(fields.spliterator(), false).toList();
        return listed.stream().filter(field -> idOrName.equals(field.path(ID).asText())).findFirst()
                .or(() -> listed.stream().filter(field -> idOrName.equals(field.path(NAME).asText())).findFirst())
                .map(field -> new FieldDefinition(field.path(ID).asText(),
                        field.path("schema").path("custom").asText().endsWith(RICH_TEXT_FIELD_TYPE)));
    }

    /**
     * The name of the issue link type whose outward and inward descriptions are these, ignoring case; empty when Jira has none.
     *
     * @throws IllegalStateException if the Jira settings are missing
     * @throws HttpCallException     if Jira did not answer within the timeout or with an error
     */
    public @NotNull Optional<String> linkTypeName(@NotNull String outward, @NotNull String inward, @NotNull Duration timeout) {
        var types = readJson(send(v3Request("issueLinkType", timeout).GET().build(), READ_POLICY).body(), JsonNode.class)
                .path("issueLinkTypes");
        return StreamSupport.stream(types.spliterator(), false)
                .filter(type -> outward.equalsIgnoreCase(type.path("outward").asText())
                        && inward.equalsIgnoreCase(type.path("inward").asText()))
                .map(type -> type.path(NAME).asText())
                .filter(name -> !name.isBlank())
                .findFirst();
    }

    /**
     * Whether Jira has a project of the key that QuAIA's account can see.
     *
     * @throws IllegalArgumentException if the key is no single URL path segment
     * @throws IllegalStateException    if the Jira settings are missing
     * @throws HttpCallException        if Jira did not answer within the timeout or with an error other than 404
     */
    public boolean hasProject(@NotNull String projectKey, @NotNull Duration timeout) {
        try {
            send(v3Request("project/%s".formatted(pathSegment(projectKey)), timeout).GET().build(), READ_POLICY);
            return true;
        } catch (HttpCallException e) {
            if (e.statusCode().equals(OptionalInt.of(NOT_FOUND))) {
                return false;
            }
            throw e;
        }
    }

    /**
     * The ID of the issue of the key.
     *
     * @throws IllegalArgumentException if the key is no single URL path segment
     * @throws IllegalStateException    if the Jira settings are missing or Jira answered without the issue's ID
     * @throws HttpCallException        if Jira did not answer within the timeout or with an error
     */
    public @NotNull String issueId(@NotNull String issueKey, @NotNull Duration timeout) {
        var answer = readIssue(connection(), "3", pathSegment(issueKey), "summary", timeout, SINGLE_ATTEMPT_POLICY);
        var id = readJson(answer, JsonNode.class).path(ID).asText();
        if (id.isBlank()) {
            throw new IllegalStateException("Jira answered the issue %s without its ID".formatted(issueKey));
        }
        return id;
    }

    /** A field of Jira's issues: its ID and whether it holds rich text, which Jira takes as a document instead of plain text. */
    public record FieldDefinition(@NotNull String id, boolean isRichText) {
    }

    /**
     * Links the inward issue, given by its key, to the outward issue, given by its ID, with the link type of the name.
     *
     * @throws IllegalStateException if the Jira settings are missing
     * @throws HttpCallException     if Jira did not answer within the timeout or with an error
     */
    public void linkIssues(@NotNull String linkType, @NotNull String inwardIssueKey, long outwardIssueId, @NotNull Duration timeout) {
        var outwardIssue = new IdReference(String.valueOf(outwardIssueId));
        var link = new IssueLinkCreation(new Named(linkType), new KeyReference(inwardIssueKey), outwardIssue);
        sendV3(postJson(v3Request("issueLink", timeout), link));
    }

    /**
     * Adds the labels to the issue, keeping the ones it has.
     *
     * @throws IllegalArgumentException if the key is no single URL path segment
     * @throws IllegalStateException    if the Jira settings are missing
     * @throws HttpCallException        if Jira did not answer within the timeout or with an error
     */
    public void addLabels(@NotNull String issueKey, @NotNull List<String> labels, @NotNull Duration timeout) {
        var additions = labels.stream().map(LabelAddition::new).toList();
        var path = "issue/%s".formatted(pathSegment(issueKey));
        sendV3(putJson(v3Request(path, timeout), new LabelsUpdate(new LabelOperations(additions))));
    }

    /**
     * Moves the issue to the status of exactly that name through the transition that leads there.
     *
     * @throws IllegalArgumentException if the key is no single URL path segment, or no transition of the issue leads to the status
     * @throws IllegalStateException    if the Jira settings are missing
     * @throws HttpCallException        if Jira did not answer within the timeout or with an error
     */
    public void transitionTo(@NotNull String issueKey, @NotNull String statusName, @NotNull Duration timeout) {
        var path = "issue/%s/transitions".formatted(pathSegment(issueKey));
        var transitions = readJson(send(v3Request(path, timeout).GET().build(), READ_POLICY).body(), JsonNode.class).path("transitions");
        var transitionId = StreamSupport.stream(transitions.spliterator(), false)
                .filter(transition -> statusName.equals(transition.path("to").path(NAME).textValue()))
                .findFirst()
                .map(transition -> transition.path(ID))
                .filter(id -> !id.isMissingNode() && !id.isNull())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Status '%s' is not a valid transition for issue %s".formatted(statusName, issueKey)));
        sendV3(postJson(v3Request(path, timeout), new TransitionRequest(new TransitionId(transitionId))));
    }

    /**
     * Every issue the JQL query finds on Jira Cloud, as Jira describes it with the given fields, read page by page; a page that Jira
     * answers as rate-limited or unavailable, or that fails on its connection or times out, is repeated.
     *
     * @throws IllegalStateException if the Jira settings are missing
     * @throws HttpCallException     if Jira did not answer within the timeout or with an error, after the repeats
     */
    public @NotNull List<JsonNode> searchIssues(@NotNull String jql, @NotNull List<String> fields) {
        var connection = connection();
        var issues = new ArrayList<JsonNode>();
        String nextPageToken = null;
        do {
            var path = "search/jql?%s".formatted(searchQuery(jql, fields, nextPageToken));
            var page = readJson(send(apiRequest(connection, "2", path, REQUEST_TIMEOUT).GET().build(), searchPolicy).body(),
                    SearchPage.class);
            issues.addAll(requireNonNullElse(page.issues(), List.of()));
            nextPageToken = page.nextPageToken();
        } while (!isBlank(nextPageToken));
        return List.copyOf(issues);
    }

    private static String searchQuery(String jql, List<String> fields, @Nullable String nextPageToken) {
        var parameters = new ArrayList<Map.Entry<String, String>>();
        parameters.add(Map.entry("jql", jql));
        for (var field : fields) {
            parameters.add(Map.entry("fields", field));
        }
        parameters.add(Map.entry("maxResults", String.valueOf(SEARCH_PAGE_SIZE)));
        if (nextPageToken != null) {
            parameters.add(Map.entry("nextPageToken", nextPageToken));
        }
        return formEncoded(parameters);
    }

    /** Whether the text is a Jira issue key: a project key of capital letters, digits and underscores, a hyphen and the number. */
    public static boolean isIssueKey(@NotNull String text) {
        return ISSUE_KEY.matcher(text).matches();
    }

    /** The start of a text that should have been an issue key, short enough to quote in a message. */
    public static @NotNull String quotableKey(@NotNull String text) {
        return text.substring(0, Math.min(text.length(), MAX_KEY_LENGTH_IN_MESSAGE));
    }

    private static void requireIssueKey(String issueKey) {
        if (!isIssueKey(issueKey)) {
            var message = "'%s' is not a Jira issue key. Pass the key of the issue you are working on, in the format like 'PROJ-123'.";
            throw retryable(message.formatted(quotableKey(issueKey)));
        }
    }

    private Connection connection() {
        var baseUrl = jiraSettings.url();
        var username = jiraSettings.username();
        var apiToken = jiraSettings.apiToken();
        if (baseUrl.isEmpty() || username.isEmpty() || apiToken.isEmpty()) {
            throw new IllegalStateException(MISSING_SETTINGS);
        }
        return new Connection(URI.create(baseUrl.get()), baseUrl.get(), basicAuthorization(username.get(), apiToken.get()));
    }

    private static String readIssue(Connection connection, String apiVersion, String issueKey, String field, Duration timeout,
                                    HttpCallPolicy policy) {
        var path = "issue/%s?fields=%s".formatted(issueKey, field);
        return send(apiRequest(connection, apiVersion, path, timeout).GET().build(), policy).body();
    }

    private static HttpRequest.Builder apiRequest(Connection connection, String apiVersion, String path, Duration timeout) {
        var url = "%s/rest/api/%s/%s".formatted(connection.baseUrlText(), apiVersion, path);
        return authorized(request(url, timeout), connection).header(ACCEPT, ContentType.JSON);
    }

    private static HttpRequest.Builder authorized(HttpRequest.Builder request, Connection connection) {
        return request.header(AUTHORIZATION, connection.authorization());
    }

    private HttpRequest.Builder v3Request(String path, Duration timeout) {
        return apiRequest(connection(), "3", path, timeout);
    }

    private static String sendV3(HttpRequest.Builder request) {
        return send(request.build(), SINGLE_ATTEMPT_POLICY).body();
    }

    private Optional<Content> modelContentOf(ListedAttachment attachment, Connection connection) {
        var fileName = attachment.filename();
        var rejectionReason = rejectionReason(attachment);
        if (rejectionReason.isPresent()) {
            LOG.info("Skipping attachment '{}' - {}.", fileName, rejectionReason.get());
            return Optional.empty();
        }
        var officeFormat = OfficeFormat.of(fileName);
        if (officeFormat.isPresent() && !documentConversion.isConfigured()) {
            LOG.error("Skipping attachment '{}' - it needs the document conversion service, whose URL (DOCUMENT_CONVERSION_SERVICE_URL) "
                    + "is not configured.", fileName);
            return Optional.empty();
        }
        var contentUrl = contentUrlOf(attachment.content(), connection);
        if (contentUrl.isEmpty()) {
            LOG.warn("Skipping attachment '{}' - its content URL is not on the configured Jira origin.", fileName);
            return Optional.empty();
        }
        var content = download(contentUrl.get(), connection);
        if (content.length > jiraSettings.attachmentMaxBytes()) {
            // Jira may omit or under-report the size that the check before the download used.
            LOG.warn("Skipping attachment '{}' - it is more than {} bytes once downloaded, exceeding the limit.", fileName,
                    jiraSettings.attachmentMaxBytes());
            return Optional.empty();
        }
        if (officeFormat.isPresent()) {
            return converted(officeFormat.get(), content, fileName);
        }
        return ModelContents.of(content, modelMediaTypeOf(attachment.mimeType()));
    }

    // The service may fail on one file; the attachment is then left out and the run goes on.
    private Optional<Content> converted(OfficeFormat format, byte[] content, String fileName) {
        try {
            return switch (format) {
                case DOCUMENT -> pdfContentOf(documentConversion.toPdf(content, fileName), fileName);
                case SPREADSHEET -> Optional.of(TextContent.from(markdownOf(documentConversion.toMarkdown(content, fileName))));
            };
        } catch (HttpCallException | IllegalStateException e) {
            LOG.error("Skipping attachment '{}' - its conversion by the document conversion service failed.", fileName, e);
            return Optional.empty();
        }
    }

    private Optional<Content> pdfContentOf(byte[] pdf, String fileName) {
        if (pdf.length > jiraSettings.attachmentMaxBytes()) {
            LOG.error("Skipping attachment '{}' - its PDF is {} bytes, exceeding the {}-byte limit.", fileName, pdf.length,
                    jiraSettings.attachmentMaxBytes());
            return Optional.empty();
        }
        return ModelContents.of(pdf, PDF_MEDIA_TYPE);
    }

    private static String markdownOf(MarkdownAnswer answer) {
        var sheets = Objects.requireNonNull(answer.sheets());
        var sections = sheets.stream().map(Sheet::markdown).collect(joining("\n\n"));
        return "%s\n\n%s".formatted(sections, WORKBOOK_SHEET_COUNT.formatted(answer.totalSheetCount(), sheets.size()));
    }

    private Optional<String> rejectionReason(ListedAttachment attachment) {
        if (hasSkipPostfix(attachment.filename())) {
            return Optional.of("it carries the skip postfix");
        }
        var isOfficeFile = OfficeFormat.of(attachment.filename()).isPresent();
        if (!isOfficeFile && (attachment.mimeType() == null || !SUPPORTED_MEDIA_TYPES.contains(modelMediaTypeOf(attachment.mimeType())))) {
            return Optional.of("its MIME type is not supported: %s".formatted(attachment.mimeType()));
        }
        if (attachment.size() > jiraSettings.attachmentMaxBytes()) {
            var reason = "it is %d bytes, exceeding the %d-byte limit";
            return Optional.of(reason.formatted(attachment.size(), jiraSettings.attachmentMaxBytes()));
        }
        return Optional.empty();
    }

    private boolean hasSkipPostfix(String fileName) {
        var skipPostfix = jiraSettings.attachmentSkipPostfix();
        return !skipPostfix.isEmpty() && stemOf(fileName).toLowerCase(Locale.ROOT).endsWith(skipPostfix.toLowerCase(Locale.ROOT));
    }

    private static String stemOf(String fileName) {
        var name = fileName.substring(fileName.lastIndexOf('/') + 1);
        int extensionStart = name.lastIndexOf('.');
        return extensionStart > 0 ? name.substring(0, extensionStart) : name;
    }

    private static String modelMediaTypeOf(String mediaType) {
        return TEXT_EQUIVALENT_MEDIA_TYPES.getOrDefault(mediaType, mediaType);
    }

    // A relative content URL is appended to JIRA_URL as it is, so a crafted one such as "@other-host/..." changes the host and fails
    // the origin check; a URL that cannot be encoded or parsed is never on the origin.
    private static Optional<URI> contentUrlOf(@Nullable String content, Connection connection) {
        if (content == null || !UTF_8.newEncoder().canEncode(content)) {
            return Optional.empty();
        }
        try {
            var url = new URI(content);
            var absoluteUrl = url.getScheme() != null ? url : new URI(connection.baseUrlText() + content);
            return isSameOrigin(absoluteUrl, connection.baseUrl()) ? Optional.of(absoluteUrl) : Optional.empty();
        } catch (URISyntaxException _) {
            return Optional.empty();
        }
    }

    private byte[] download(URI contentUrl, Connection connection) {
        int readLimit = (int) Math.min(jiraSettings.attachmentMaxBytes() + 1L, MAX_ARRAY_LENGTH);
        return HttpCalls.download(contentUrl.toString(), Map.of(AUTHORIZATION, connection.authorization()),
                jiraSettings.attachmentDownloadTimeout(), readLimit, SINGLE_ATTEMPT_POLICY);
    }

    /**
     * The attachments of a Jira issue as the material a model reads with the issue.
     */
    public static final class IssueMaterial {
        private static final String ATTACHMENT_MARKER = "=== Attachment %d of %d: \"%s\" - %s ===";
        private static final String START = "start";
        private static final String END = "end";
        private static final int PARTS_PER_ATTACHMENT = 3;
        private static final Pattern MARKER_BREAKING_CHARACTERS = Pattern.compile("[\\p{Cntrl}\"]");

        private IssueMaterial() {
        }

        /** Every attachment between a start and an end marker with its position and file name, in the order of the attachments. */
        public static @NotNull List<Content> labelledAttachments(@NotNull SequencedMap<String, Content> attachments) {
            var material = new ArrayList<Content>(attachments.size() * PARTS_PER_ATTACHMENT);
            var position = 0;
            for (var attachment : attachments.entrySet()) {
                position++;
                material.add(markerOf(position, attachments.size(), attachment.getKey(), START));
                material.add(attachment.getValue());
                material.add(markerOf(position, attachments.size(), attachment.getKey(), END));
            }
            return List.copyOf(material);
        }

        // The file name comes from the issue, so a line break or a quote in it could imitate another marker.
        private static TextContent markerOf(int position, int count, String fileName, String edge) {
            var safeName = MARKER_BREAKING_CHARACTERS.matcher(fileName).replaceAll("_");
            return TextContent.from(ATTACHMENT_MARKER.formatted(position, count, safeName, edge));
        }
    }
}
