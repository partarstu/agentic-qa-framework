// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.google.common.collect.Lists;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;

/**
 * The Confluence Cloud REST API v2: the spaces, pages with their storage bodies and attachments given to it, page listings split behind
 * {@code _links.next} cursors when asked, downloads redirected to another origin, and an attachment listing that refuses a sort order
 * outside the API's enum with a 400; every request is recorded.
 */
public final class ConfluenceDouble extends WireMockDouble {
    private static final String API = "/wiki/api/v2";
    private static final String SPACES_PATH = API + "/spaces";
    private static final String PAGE_PATH = API + "/pages/([^/]+)";
    private static final String ATTACHMENTS_PATH = PAGE_PATH + "/attachments";
    private static final Pattern ATTACHMENTS = Pattern.compile(ATTACHMENTS_PATH);
    private static final String DOWNLOAD_PREFIX = "/wiki/download/";
    private static final String SORT_ORDERS = "-?(created|modified)-date";
    private static final int ACCEPTED = 1;
    private static final int REFUSED = 5;
    private static final int BAD_REQUEST = 400;
    private static final String CURSOR = "cursor";

    private final Map<String, Map<String, JsonNode>> pagesBySpaceId = new LinkedHashMap<>();
    private int listingPageSize = Integer.MAX_VALUE;

    /** One attachment listing as it reached Confluence: the page it was asked for and its sort order, if any. */
    public record AttachmentListing(@NotNull String pageId, @Nullable String sort) {
    }

    public ConfluenceDouble() {
        this(DYNAMIC_PORT);
    }

    /** Starts the double on the port, for a stack whose services reach Confluence at a fixed address. */
    public ConfluenceDouble(int port) {
        super(port);
        server.stubFor(get(urlPathEqualTo(SPACES_PATH)).willReturn(okJson(results(List.of()))));
        server.stubFor(get(urlPathMatching(ATTACHMENTS_PATH)).atPriority(REFUSED).willReturn(okJson("""
                {"errors": [{"status": 400, "code": "INVALID_REQUEST_PARAMETER",
                             "title": "Provided value for 'sort' is not the correct type. Expected type is AttachmentSortOrder"}]}""")
                .withStatus(BAD_REQUEST)));
    }

    /** Adds a space, found by its key from now on, without pages. */
    public void addSpace(@NotNull String key, @NotNull String id) {
        pagesBySpaceId.put(id, new LinkedHashMap<>());
        server.stubFor(get(urlPathEqualTo(SPACES_PATH)).withQueryParam("keys", equalTo(key))
                .willReturn(okJson(results(List.of(instance.objectNode().put("id", id).put("key", key).put("name", key))))));
        stubPageListing(id);
    }

    /** Adds the page to its space, or replaces it: the space lists it without its body, and a read of the page returns all of it. */
    public void putPage(@NotNull JsonNode page) {
        var spaceId = page.path("spaceId").asText();
        var pageId = page.path("id").asText();
        pagesBySpaceId.get(spaceId).put(pageId, page.deepCopy());
        server.stubFor(get(urlPathEqualTo("%s/pages/%s".formatted(API, pageId))).willReturn(okJson(page.toString())));
        stubPageListing(spaceId);
    }

    /** Splits every page listing of a space from now on into pages of the size, each but the last ending in a cursor. */
    public void pageListingsBy(int pageSize) {
        listingPageSize = pageSize;
        for (var spaceId : pagesBySpaceId.keySet()) {
            stubPageListing(spaceId);
        }
    }

    /** Sets the attachments the page lists from now on, each in the API's shape with its relative download link. */
    public void putAttachments(@NotNull String pageId, @NotNull List<JsonNode> attachments) {
        var listing = okJson(results(attachments));
        var path = urlPathEqualTo("%s/pages/%s/attachments".formatted(API, pageId));
        server.stubFor(get(path).atPriority(ACCEPTED).withQueryParam("sort", matching(SORT_ORDERS)).willReturn(listing));
        server.stubFor(get(path).atPriority(ACCEPTED).withQueryParam("sort", absent()).willReturn(listing));
    }

    /** Serves the content at {@code /download/<file name>} below the site's {@code /wiki} path, through a redirect to another origin. */
    public void serveDownload(@NotNull String fileName, byte @NotNull [] content, @NotNull String mediaType) {
        serveRedirected("%s%s".formatted(DOWNLOAD_PREFIX, fileName), ok().withBody(content).withHeader("Content-Type", mediaType));
    }

    /** The keys asked for by every space lookup, in the order they arrived. */
    public @NotNull List<String> spaceLookups() {
        return requests(getRequestedFor(urlPathEqualTo(SPACES_PATH))).stream()
                .map(request -> String.join(",", request.queryParameter("keys").values()))
                .toList();
    }

    /** The number of page listings of any space. */
    public int pageListingCount() {
        return requests(getRequestedFor(urlPathMatching(SPACES_PATH + "/[^/]+/pages"))).size();
    }

    /** The ids of the pages read one by one, in the order they arrived. */
    public @NotNull List<String> pageReads() {
        return requests(getRequestedFor(urlPathMatching(PAGE_PATH))).stream()
                .map(request -> request.getUrl().split("\\?", 2)[0].substring((API + "/pages/").length()))
                .toList();
    }

    /** Every attachment listing, in the order they arrived. */
    public @NotNull List<AttachmentListing> attachmentListings() {
        return requests(getRequestedFor(urlPathMatching(ATTACHMENTS_PATH))).stream().map(ConfluenceDouble::listingOf).toList();
    }

    /** The path of every request that reached the double, in the order they arrived. */
    public @NotNull List<String> requestedPaths() {
        return requests(anyRequestedFor(anyUrl())).stream().map(request -> request.getUrl().split("\\?", 2)[0]).toList();
    }

    /** The file names of the downloads, once per download, in the order they arrived. */
    public @NotNull List<String> downloadedFileNames() {
        return requests(getRequestedFor(urlPathMatching(DOWNLOAD_PREFIX + ".+"))).stream()
                .map(request -> request.getUrl().split("\\?", 2)[0].substring(DOWNLOAD_PREFIX.length()))
                .toList();
    }

    private void stubPageListing(String spaceId) {
        var listed = new ArrayList<JsonNode>();
        for (var page : pagesBySpaceId.get(spaceId).values()) {
            var withoutBody = (ObjectNode) page.deepCopy();
            withoutBody.remove("body");
            listed.add(withoutBody);
        }
        var path = "%s/%s/pages".formatted(SPACES_PATH, spaceId);
        var pages = listed.isEmpty() ? List.of(List.<JsonNode>of()) : Lists.partition(listed, listingPageSize);
        for (int index = 0; index < pages.size(); index++) {
            var cursor = index == 0 ? absent() : equalTo("page-%d".formatted(index));
            var next = index + 1 < pages.size() ? "%s?%s=page-%d&limit=%d".formatted(path, CURSOR, index + 1, listingPageSize) : null;
            server.stubFor(get(urlPathEqualTo(path)).withQueryParam(CURSOR, cursor).willReturn(okJson(results(pages.get(index), next))));
        }
    }

    private static AttachmentListing listingOf(LoggedRequest request) {
        var matcher = ATTACHMENTS.matcher(request.getUrl().split("\\?", 2)[0]);
        if (!matcher.matches()) {
            throw new IllegalStateException("Not an attachment listing URL: %s".formatted(request.getUrl()));
        }
        var sort = request.queryParameter("sort");
        return new AttachmentListing(matcher.group(1), sort.isPresent() ? sort.firstValue() : null);
    }

    private static String results(List<? extends JsonNode> results) {
        return results(results, null);
    }

    private static String results(List<? extends JsonNode> results, @Nullable String next) {
        var answer = instance.objectNode();
        answer.putArray("results").addAll(results);
        var links = answer.putObject("_links");
        if (next != null) {
            links.put("next", next);
        }
        return answer.toString();
    }
}
