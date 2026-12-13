// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.ConfluenceSettings;
import org.quaia.core.clients.confluence.ConfluenceClient;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluencePage;
import org.quaia.core.integration.ConfluenceDouble.AttachmentListing;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConfluenceDoubleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ConfluenceDouble confluence = new ConfluenceDouble();

    @AfterEach
    void stop() {
        confluence.close();
    }

    @Test
    void theClient_shouldFindTheSpace_listItsPagesWithoutBodies_readAPageWithItsBody_listItsAttachmentsAndDownloadThem() throws Exception {
        confluence.addSpace("DOC", "9001");
        confluence.putPage(JSON.readTree("""
                {"id": "6606", "status": "current", "title": "Home", "spaceId": "9001", "version": {"number": 4},
                 "body": {"storage": {"representation": "storage", "value": "<p>Hello</p>"}},
                 "_links": {"webui": "/spaces/DOC/pages/6606"}}"""));
        confluence.putAttachments("6606", List.of(JSON.readTree("""
                {"id": "att-1", "status": "current", "title": "notes.txt", "pageId": "6606", "mediaType": "text/plain",
                 "fileSize": 5, "version": {"number": 1}, "downloadLink": "/download/notes.txt"}""")));
        confluence.serveDownload("notes.txt", "notes".getBytes(UTF_8), "text/plain");
        var client = new ConfluenceClient(configOf(confluence.baseUrl()).confluence());

        var spaceId = client.spaceId("DOC");
        var listed = client.pagesInSpace(spaceId);
        var page = client.page("6606").orElseThrow();
        var attachments = client.pageAttachments("6606");
        var content = client.downloadAttachment(attachments.getFirst().downloadLink(), 100);

        assertThat(spaceId).isEqualTo("9001");
        assertThat(listed).singleElement().satisfies(listedPage -> assertThat(listedPage.storageBody()).isNull());
        assertThat(page.storageBody()).isEqualTo("<p>Hello</p>");
        assertThat(client.webUrl(page.webUiLink())).isEqualTo("%s/wiki/spaces/DOC/pages/6606".formatted(confluence.baseUrl()));
        assertThat(attachments).singleElement().satisfies(attachment -> assertThat(attachment.title()).isEqualTo("notes.txt"));
        assertThat(content).isEqualTo("notes".getBytes(UTF_8));
        assertThat(confluence.spaceLookups()).containsExactly("DOC");
        assertThat(confluence.pageListingCount()).isEqualTo(1);
        assertThat(confluence.pageReads()).containsExactly("6606");
        assertThat(confluence.attachmentListings()).containsExactly(new AttachmentListing("6606", "created-date"));
        assertThat(confluence.downloadedFileNames()).containsExactly("notes.txt");
    }

    @Test
    void putPage_shouldReplaceThePageInItsSpacesListing() throws Exception {
        confluence.addSpace("DOC", "9001");
        confluence.putPage(JSON.readTree("{\"id\": \"1\", \"title\": \"Old\", \"spaceId\": \"9001\", \"_links\": {}}"));
        confluence.putPage(JSON.readTree("{\"id\": \"1\", \"title\": \"New\", \"spaceId\": \"9001\", \"_links\": {}}"));

        var listed = new ConfluenceClient(configOf(confluence.baseUrl()).confluence()).pagesInSpace("9001");

        assertThat(listed).singleElement().satisfies(page -> assertThat(page.title()).isEqualTo("New"));
    }

    @Test
    void theClient_shouldFindNoSpace_forAKeyTheDoubleWasNotGiven() {
        var client = new ConfluenceClient(configOf(confluence.baseUrl()).confluence());

        assertThatThrownBy(() -> client.spaceId("NOSUCHSPACE")).isInstanceOf(NoSuchElementException.class)
                .hasMessage("No Confluence space found for key 'NOSUCHSPACE'.");
    }

    @Test
    void attachmentListing_shouldBeRefusedWith400_forASortOrderOutsideTheApisEnum_andStillBeRecorded() throws Exception {
        confluence.putAttachments("6606", List.of());

        try (var http = HttpClient.newHttpClient()) {
            var accepted = http.send(HttpRequest.newBuilder(URI.create(
                    "%s/wiki/api/v2/pages/6606/attachments?sort=-modified-date".formatted(confluence.baseUrl()))).build(),
                    BodyHandlers.ofString());
            var url = URI.create("%s/wiki/api/v2/pages/6606/attachments?sort=created".formatted(confluence.baseUrl()));
            var refused = http.send(HttpRequest.newBuilder(url).build(), BodyHandlers.ofString());

            assertThat(accepted.statusCode()).isEqualTo(200);
            assertThat(refused.statusCode()).isEqualTo(400);
            assertThat(JSON.readTree(refused.body()).path("errors").path(0).path("code").asText()).isEqualTo("INVALID_REQUEST_PARAMETER");
        }
        assertThat(confluence.attachmentListings()).extracting(AttachmentListing::sort).containsExactly("-modified-date", "created");
    }

    @Test
    void pageListingsBy_shouldSplitTheListingBehindNextCursors_thatTheClientFollows() throws Exception {
        confluence.addSpace("DOC", "9001");
        for (var id : List.of("1", "2", "3")) {
            confluence.putPage(JSON.readTree("{\"id\": \"%s\", \"title\": \"Page %s\", \"spaceId\": \"9001\", \"_links\": {}}"
                    .formatted(id, id)));
        }
        confluence.pageListingsBy(2);

        var listed = new ConfluenceClient(configOf(confluence.baseUrl()).confluence()).pagesInSpace("9001");

        assertThat(listed).extracting(ConfluencePage::title).containsExactly("Page 1", "Page 2", "Page 3");
        assertThat(confluence.pageListingCount()).isEqualTo(2);
    }

    @Test
    void serveDownload_shouldRedirectToAnotherOrigin_thatTheClientReachesWithoutTheCredentials() {
        confluence.serveDownload("notes.txt", "notes".getBytes(UTF_8), "text/plain");

        var content = new ConfluenceClient(configOf(confluence.baseUrl()).confluence()).downloadAttachment("/download/notes.txt", 100);

        assertThat(content).isEqualTo("notes".getBytes(UTF_8));
        assertThat(confluence.downloadedFileNames()).containsExactly("notes.txt");
        assertThat(confluence.redirectedFetches()).singleElement().satisfies(fetch -> {
            assertThat(fetch.getHost()).isEqualTo("127.0.0.1");
            assertThat(fetch.containsHeader("Authorization")).isFalse();
        });
    }

    private static AgentConfig configOf(String siteUrl) {
        var config = mock(AgentConfig.class);
        when(config.confluence()).thenReturn(new ConfluenceSettings(Optional.of(siteUrl),
                Optional.of("smoke"),
                Optional.of("confluence-token"),
                50,
                1,
                Duration.ofSeconds(5)));
        return config;
    }
}
