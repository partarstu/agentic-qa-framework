// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.SharePointSettings;
import org.quaia.core.clients.graph.GraphClient;
import org.quaia.core.clients.graph.GraphClient.DeltaResyncRequiredException;
import org.quaia.core.clients.graph.GraphClient.DriveItem;
import org.quaia.core.integration.GraphDouble.Download;
import org.quaia.core.integration.GraphDouble.TokenRequest;

import java.util.List;
import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GraphDoubleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DRIVE = "drive-harness";

    private final GraphDouble graph = new GraphDouble(DRIVE);

    @AfterEach
    void stop() {
        graph.close();
    }

    @Test
    void theClient_shouldGetATokenByClientCredentials_enumerateTheItems_followTheOwnDeltaLink_andDownloadTheContent() throws Exception {
        graph.listItems(List.of(JSON.readTree("""
                {"id": "file-pdf", "name": "policy.pdf", "file": {"mimeType": "application/pdf"}, "size": 3, "cTag": "c1", "eTag": "e1",
                 "parentReference": {"id": "docs-folder", "driveId": "drive-harness"}}""")));
        graph.serveContent("file-pdf", "pdf".getBytes(UTF_8));
        var client = new GraphClient(configOf(graph.baseUrl()).sharePoint());

        var page = client.deltaPage(DRIVE, null);
        var resumed = client.deltaPage(DRIVE, page.deltaLink());
        var content = client.downloadItem(DRIVE, "file-pdf", 100);

        assertThat(page.items()).extracting(DriveItem::id, DriveItem::name, DriveItem::hasFile).containsExactly(
                tuple("file-pdf", "policy.pdf", true));
        assertThat(page.deltaLink()).isEqualTo(graph.ownDeltaLink());
        assertThat(page.nextLink()).isNull();
        assertThat(resumed.items()).hasSize(1);
        assertThat(content).isEqualTo("pdf".getBytes(UTF_8));
        assertThat(graph.tokenRequests()).containsExactly(new TokenRequest("smoke-tenant", "client_credentials"));
        assertThat(graph.deltaDrives()).containsExactly(DRIVE, DRIVE);
        assertThat(graph.downloads()).containsExactly(new Download(DRIVE, "file-pdf"));
    }

    @Test
    void handOutDeltaLink_shouldEndTheEnumerationInTheGivenLink_untilItIsTakenBack() {
        var client = new GraphClient(configOf(graph.baseUrl()).sharePoint());
        var foreignLink = "http://attacker.invalid/drives/drive-harness/root/delta?token=stolen";

        graph.handOutDeltaLink(foreignLink);
        var handedOut = client.deltaPage(DRIVE, null).deltaLink();
        graph.handOutDeltaLink(null);

        assertThat(handedOut).isEqualTo(foreignLink);
        assertThat(client.deltaPage(DRIVE, null).deltaLink()).isEqualTo(graph.ownDeltaLink());
        assertThatThrownBy(() -> client.deltaPage(DRIVE, foreignLink)).isInstanceOf(DeltaResyncRequiredException.class);
    }

    @Test
    void pageDeltaBy_shouldSplitTheEnumerationBehindNextLinksOnItsOwnOrigin_beforeTheDeltaLink() throws Exception {
        graph.listItems(List.of(item("a"), item("b"), item("c")));
        graph.pageDeltaBy(2);
        var client = new GraphClient(configOf(graph.baseUrl()).sharePoint());

        var first = client.deltaPage(DRIVE, null);
        var second = client.deltaPage(DRIVE, first.nextLink());

        assertThat(first.items()).extracting(DriveItem::id).containsExactly("a", "b");
        assertThat(first.nextLink()).startsWith(graph.baseUrl()).endsWith("$skiptoken=page-1");
        assertThat(first.deltaLink()).isNull();
        assertThat(second.items()).extracting(DriveItem::id).containsExactly("c");
        assertThat(second.nextLink()).isNull();
        assertThat(second.deltaLink()).isEqualTo(graph.ownDeltaLink());
    }

    @Test
    void serveContent_shouldRedirectToAnotherOrigin_thatTheClientReachesWithoutTheToken() {
        graph.serveContent("file-pdf", "pdf".getBytes(UTF_8));

        var content = new GraphClient(configOf(graph.baseUrl()).sharePoint()).downloadItem(DRIVE, "file-pdf", 100);

        assertThat(content).isEqualTo("pdf".getBytes(UTF_8));
        assertThat(graph.downloads()).containsExactly(new Download(DRIVE, "file-pdf"));
        assertThat(graph.redirectedFetches()).singleElement().satisfies(fetch -> {
            assertThat(fetch.getHost()).isEqualTo("127.0.0.1");
            assertThat(fetch.containsHeader("Authorization")).isFalse();
        });
    }

    private static JsonNode item(String id) throws Exception {
        return JSON.readTree("""
                {"id": "%s", "name": "%s.pdf", "file": {"mimeType": "application/pdf"}, "size": 3, "cTag": "c", "eTag": "e",
                 "parentReference": {"id": "docs-folder", "driveId": "drive-harness"}}""".formatted(id, id));
    }

    private static AgentConfig configOf(String baseUrl) {
        var config = mock(AgentConfig.class);
        when(config.sharePoint()).thenReturn(new SharePointSettings(Optional.of("smoke-tenant"),
                Optional.of("smoke-client"),
                Optional.of("smoke-secret"),
                baseUrl,
                baseUrl));
        return config;
    }
}
