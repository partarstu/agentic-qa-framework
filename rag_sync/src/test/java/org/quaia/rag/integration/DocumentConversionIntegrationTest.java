// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.quaia.rag.sync.confluence.ConfluenceAttachments;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.LoggedMessages.loggedLinesOf;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.rag.integration.RagSyncStack.DOCUMENTS_COLLECTION;
import static org.quaia.rag.integration.RagSyncStack.RENAME_SPACE_KEY;

@Tag("integration")
class DocumentConversionIntegrationTest {
    private static final String WORKBOOK = "limits.xls";

    @Test
    void sync_shouldSkipAWorkbookAsAnError_withoutDownloadingIt_andComplete_whenTheConversionServiceIsNotSetUp() {
        try (var stack = new RagSyncStack(Map.of("DOCUMENT_CONVERSION_SERVICE_URL", ""))) {
            var lines = loggedLinesOf(ConfluenceAttachments.class,
                    () -> assertThat(syncTheSpace(stack).path("status").asText()).isEqualTo("completed"));

            assertThat(lines).contains("ERROR Skipping Confluence item attachment:att-4 in %s: '.xls' needs the document conversion %s"
                    .formatted(RENAME_SPACE_KEY, "service, whose URL (DOCUMENT_CONVERSION_SERVICE_URL) is not configured"));
            assertThat(stack.confluence.downloadedFileNames()).doesNotContain(WORKBOOK).contains("notes.txt");
            assertThat(storedAttachmentNames(stack)).containsExactly("notes.txt");
        }
    }

    @Test
    void sync_shouldFailAWorkbook_andTryItAgainOnTheNextSync_whenTheConversionServiceGivesNoAnswer() {
        var unanswered = Map.of("DOCUMENT_CONVERSION_SERVICE_URL", "http://localhost:%d".formatted(freePort()),
                "DOCUMENT_CONVERSION_SERVICE_MAX_RETRIES", "0");
        try (var stack = new RagSyncStack(unanswered)) {
            assertThat(syncTheSpace(stack).path("status").asText()).isEqualTo("completed_with_errors");
            assertThat(syncTheSpace(stack).path("status").asText()).isEqualTo("completed_with_errors");

            assertThat(stack.confluence.downloadedFileNames()).filteredOn(WORKBOOK::equals).hasSize(2);
            assertThat(storedAttachmentNames(stack)).containsExactly("notes.txt");
        }
    }

    private static JsonNode syncTheSpace(RagSyncStack stack) {
        var answer = stack.sync("confluence", Map.of("spaceKey", RENAME_SPACE_KEY));
        assertThat(answer.status()).isEqualTo(200);
        return answer.body().path("details");
    }

    private static List<String> storedAttachmentNames(RagSyncStack stack) {
        return stack.payloads(DOCUMENTS_COLLECTION).stream()
                .filter(payload -> payload.path("contentKind").asText().equals("attachment"))
                .map(payload -> payload.path("attachmentName").asText())
                .distinct()
                .toList();
    }
}
