// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchAny;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;

import java.util.Collection;
import java.util.List;

import static java.util.Objects.requireNonNullElse;

/**
 * A Jira issue as the vector database stores it, whose required fields are checked because the payload comes from outside;
 * {@code updatedAt} is the ISO 8601 time of its last update.
 */
public record JiraIssue(
        @NotNull Long id,
        @NotNull String key,
        @NotNull String summary,
        @NotNull String description,
        @NotNull String issueType,
        @Nullable String status,
        @Nullable String projectKey,
        @Nullable String source,
        @Nullable String updatedAt) {

    public static final String PROJECT_KEY_FIELD = "projectKey";
    public static final String ISSUE_TYPE_FIELD = "issueType";
    public static final String STATUS_FIELD = "status";
    /** The fields of a Jira REST search that {@link #ofRestIssue(JsonNode, String)} reads. */
    public static final List<String> REST_FIELDS = List.of("summary", "description", "status", "issuetype", "updated");

    public JiraIssue {
        requirePresent(id, "id");
        requirePresent(key, "key");
        requirePresent(summary, "summary");
        requirePresent(description, "description");
        requirePresent(issueType, ISSUE_TYPE_FIELD);
    }

    /** The issue of the project as Jira's REST API v2 answers it with the {@link #REST_FIELDS}. */
    public static @NotNull JiraIssue ofRestIssue(@NotNull JsonNode issue, @Nullable String projectKey) {
        var fields = issue.path("fields");
        var summary = requireNonNullElse(fields.path("summary").textValue(), "");
        var description = requireNonNullElse(fields.path("description").textValue(), "");
        return new JiraIssue(Long.parseLong(issue.path("id").asText()), issue.path("key").textValue(), summary, description,
                fields.path("issuetype").path("name").textValue(), fields.path("status").path("name").textValue(), projectKey, null,
                fields.path("updated").textValue());
    }

    /** The text whose embedding indexes the issue: its summary and its description, separated by a blank line. */
    public @NotNull String embeddingText() {
        return "%s\n\n%s".formatted(summary, description);
    }

    /** The filter of the stored issues of the project. */
    public static @NotNull VectorFilter projectFilter(@NotNull String projectKey) {
        return new VectorFilter(List.of(new FieldCondition(PROJECT_KEY_FIELD, new MatchValue(projectKey))), List.of());
    }

    /** The filter of the duplicate candidates of a new issue: the stored issues of the project and the type, none in a terminal status. */
    public static @NotNull VectorFilter duplicateCandidatesFilter(@NotNull String projectKey, @NotNull String issueType,
                                                                  @NotNull Collection<String> terminalStatuses) {
        var must = List.of(new FieldCondition(ISSUE_TYPE_FIELD, new MatchValue(issueType)),
                new FieldCondition(PROJECT_KEY_FIELD, new MatchValue(projectKey)));
        var mustNot = terminalStatuses.isEmpty()
                ? List.<FieldCondition>of()
                : List.of(new FieldCondition(STATUS_FIELD, new MatchAny(List.copyOf(terminalStatuses))));
        return new VectorFilter(must, mustNot);
    }

    private static void requirePresent(Object value, String field) {
        if (value == null) {
            throw new IllegalArgumentException("A Jira issue needs its '%s'".formatted(field));
        }
    }
}
