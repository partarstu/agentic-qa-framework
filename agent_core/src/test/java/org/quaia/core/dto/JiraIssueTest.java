// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.junit.jupiter.api.Test;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchAny;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.core.utils.JsonMappers.toJson;

class JiraIssueTest {
    private static final String REQUIRED_FIELDS_BUT_ID = """
            , "key": "PROJ-1", "summary": "s", "description": "d", "issueType": "Bug"}""";

    @Test
    void jiraIssue_shouldBeReadFromTheVectorDatabasePayload_ignoringUnknownFields() {
        var payload = """
                {"id": 10042, "key": "PROJ-42", "summary": "Login fails", "description": "Steps...", "issueType": "Bug",
                 "status": "Open", "projectKey": "PROJ", "source": "jira", "updatedAt": "2025-01-15T10:30:00Z", "labels": ["ui"]}""";

        assertThat(fromJson(payload, JiraIssue.class)).isEqualTo(
                new JiraIssue(10042L, "PROJ-42", "Login fails", "Steps...", "Bug", "Open", "PROJ", "jira", "2025-01-15T10:30:00Z"));
    }

    @Test
    void jiraIssue_shouldLeaveItsOptionalFieldsUnset_whenThePayloadHasNone() {
        var payload = "{\"id\": 1, \"key\": \"PROJ-1\", \"summary\": \"s\", \"description\": \"\", \"issueType\": \"Bug\"}";

        assertThat(fromJson(payload, JiraIssue.class)).isEqualTo(new JiraIssue(1L, "PROJ-1", "s", "", "Bug", null, null, null, null));
    }

    @Test
    void jiraIssue_shouldFailToParse_whenARequiredFieldIsMissing() {
        assertThatThrownBy(() -> fromJson("{\"key\": \"PROJ-1\", \"summary\": \"s\", \"description\": \"d\", \"issueType\": \"Bug\"}",
                JiraIssue.class)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fromJson("{\"id\": 1, \"key\": \"PROJ-1\", \"summary\": \"s\", \"issueType\": \"Bug\"}",
                JiraIssue.class)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("description");
    }

    @Test
    void jiraIssue_shouldFailToParse_whenTheIdIsNullOrNotAnInteger() {
        assertThatThrownBy(() -> fromJson("{\"id\": null%s".formatted(REQUIRED_FIELDS_BUT_ID), JiraIssue.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("'id'");
        assertThatThrownBy(() -> fromJson("{\"id\": 10042.7%s".formatted(REQUIRED_FIELDS_BUT_ID), JiraIssue.class))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void embeddingText_shouldBeTheSummaryAndTheDescription_separatedByABlankLine() {
        var issue = new JiraIssue(7L, "PROJ-7", "Login fails", "Steps:\r\n1. open", "Bug", null, null, null, null);

        assertThat(issue.embeddingText()).isEqualTo("Login fails\n\nSteps:\r\n1. open");
    }

    @Test
    void embeddingText_shouldEndWithTheBlankLine_whenTheDescriptionIsEmpty() {
        assertThat(new JiraIssue(7L, "PROJ-7", "Login fails", "", "Bug", null, null, null, null).embeddingText())
                .isEqualTo("Login fails\n\n");
    }

    @Test
    void jiraIssue_shouldBeStoredWithEveryFieldInCamelCase_itsUnsetFieldsAsNull() {
        var issue = new JiraIssue(10042L, "PROJ-42", "Login fails", "", "Bug", "Done", "PROJ", null, "2025-01-15T10:30:00.000+0000");

        assertThat(toJson(issue)).isEqualTo("""
                {"id":10042,"key":"PROJ-42","summary":"Login fails","description":"","issueType":"Bug","status":"Done",\
                "projectKey":"PROJ","source":null,"updatedAt":"2025-01-15T10:30:00.000+0000"}""");
    }

    @Test
    void projectFilter_shouldMatchTheStoredProjectKey() {
        assertThat(JiraIssue.projectFilter("PROJ")).isEqualTo(
                new VectorFilter(List.of(new FieldCondition("projectKey", new MatchValue("PROJ"))), List.of()));
    }

    @Test
    void duplicateCandidatesFilter_shouldMatchTheTypeAndTheProject_andExcludeTheTerminalStatuses() {
        assertThat(JiraIssue.duplicateCandidatesFilter("PROJ", "Bug", List.of("Done", "Closed"))).isEqualTo(new VectorFilter(
                List.of(new FieldCondition("issueType", new MatchValue("Bug")), new FieldCondition("projectKey", new MatchValue("PROJ"))),
                List.of(new FieldCondition("status", new MatchAny(List.of("Done", "Closed"))))));
    }

    @Test
    void duplicateCandidatesFilter_shouldExcludeNothing_whenNoStatusIsTerminal() {
        assertThat(JiraIssue.duplicateCandidatesFilter("PROJ", "Bug", List.of()).mustNot()).isEmpty();
    }
}
