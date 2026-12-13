// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.integration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.quaia.core.integration.GraphDouble.Download;
import org.quaia.core.integration.GraphDouble.TokenRequest;
import org.quaia.rag.integration.RagSyncStack.Answer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.rag.integration.RagSyncStack.fieldNamesOf;
import static org.quaia.rag.integration.RagSyncStack.DRIVE_ID;
import static org.quaia.rag.integration.RagSyncStack.SHAREPOINT_COLLECTION;
import static org.quaia.rag.integration.RagSyncStack.SHAREPOINT_FILE_NAME;
import static org.quaia.rag.integration.RagSyncStack.TENANT;

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharePointSyncIntegrationTest {
    private RagSyncStack stack;
    private Answer answer;

    @BeforeAll
    void syncTheDrive() {
        stack = new RagSyncStack();
        answer = stack.sync("sharepoint", Map.of("driveId", DRIVE_ID));
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @Test
    void sync_shouldAnswer200_withTheFileProcessed_andCompleted() {
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body().path("details").path("status").asText()).isEqualTo("completed");
        assertThat(answer.body().path("details").path("processedCount").asInt()).isEqualTo(1);
    }

    @Test
    void sync_shouldAuthenticateWithTheClientCredentialsGrantOfTheTenant() {
        assertThat(stack.graph.tokenRequests()).contains(new TokenRequest(TENANT, "client_credentials"));
    }

    @Test
    void sync_shouldStoreTheFileInTheSharePointCollection_withItsFolderChainAndOnlyTheDenseVector() {
        var point = stack.qdrant.points(SHAREPOINT_COLLECTION).getFirst();
        var payload = point.path("payload");

        assertThat(payload.path("source").asText()).isEqualTo("sharepoint");
        assertThat(payload.path("documentName").asText()).isEqualTo(SHAREPOINT_FILE_NAME);
        assertThat(payload.path("folderPath").asText()).isEqualTo("Docs");
        assertThat(payload.path("folderAncestors").valueStream().map(ancestor -> ancestor.asText()).toList()).containsExactly("Docs");
        assertThat(payload.path("driveId").asText()).isEqualTo(DRIVE_ID);
        assertThat(payload.path("breadcrumb").asText()).contains("Docs");
        assertThat(fieldNamesOf(point.path("vector"))).containsExactly("dense");
    }

    @Test
    void sync_shouldDownloadTheFileContent() {
        assertThat(stack.graph.downloads()).contains(new Download(DRIVE_ID, "file-pdf"));
    }

    @Test
    void sync_shouldNeverFollowADeltaLinkOnAnotherOrigin_andEnumerateTheDriveInFullInstead() {
        stack.graph.handOutDeltaLink("http://attacker.invalid/drives/drive-harness/root/delta?token=stolen");
        try {
            for (int run = 0; run < 2; run++) {
                var rerun = stack.sync("sharepoint", Map.of("driveId", DRIVE_ID));

                assertThat(rerun.status()).isEqualTo(200);
                assertThat(rerun.body().path("details").path("status").asText()).isEqualTo("completed");
            }
        } finally {
            stack.graph.handOutDeltaLink(null);
        }

        assertThat(stack.graph.deltaDrives()).isNotEmpty().containsOnly(DRIVE_ID);
    }
}
