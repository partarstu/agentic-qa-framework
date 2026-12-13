// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Test;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;

import java.util.List;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.core.utils.JsonMappers.toJson;

class IncidentCreationResultTest {
    private static final DuplicateIssue DUPLICATE = new DuplicateIssue("10042", "PROJ-42", "Same failing step and error");

    @Test
    void incidentCreationResult_shouldBeWrittenWithEveryFieldAndAnIntegerIncidentId() {
        var result = new IncidentCreationResult("No attachments were found", 10_077L, "PROJ-77", List.of());

        assertThat(toJson(result)).isEqualTo("""
                {"llmComments":"No attachments were found","incidentId":10077,"incidentKey":"PROJ-77","duplicates":[]}""");
    }

    @Test
    void incidentCreationResult_shouldWriteItsNullFields_whenDuplicatesStoppedTheCreation() {
        var result = new IncidentCreationResult(null, null, null, List.of(DUPLICATE));

        assertThat(toJson(result)).isEqualTo("""
                {"llmComments":null,"incidentId":null,"incidentKey":null,"duplicates":\
                [{"issueId":"10042","issueKey":"PROJ-42","message":"Same failing step and error"}]}""");
    }

    @Test
    void incidentCreationResult_shouldReadBackWhatItWrote() {
        var result = new IncidentCreationResult(null, 10_077L, "PROJ-77", List.of(DUPLICATE));

        assertThat(fromJson(toJson(result), IncidentCreationResult.class)).isEqualTo(result);
    }

    @Test
    void incidentCreationResultTool_shouldLeaveTheCommentsAndTheIdOptional_andRequireTheKeyAndTheDuplicates() {
        var tools = toolSpecificationsFrom(IncidentCreationResult.class);
        assertThat(tools).hasSize(1);
        var result = (JsonObjectSchema) tools.getFirst().parameters().properties().get("result");

        assertThat(result.properties()).containsOnlyKeys("llmComments", "incidentId", "incidentKey", "duplicates");
        assertThat(result.required()).containsExactlyInAnyOrder("incidentKey", "duplicates");
    }
}
