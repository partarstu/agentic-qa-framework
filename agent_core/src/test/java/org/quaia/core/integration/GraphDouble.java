// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.google.common.collect.Lists;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URLDecoder;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toMap;

/**
 * Microsoft Entra's token endpoint and the Microsoft Graph drive API on one origin: a client-credentials token, a delta enumeration of
 * the drive items given to it, split behind {@code @odata.nextLink} pages when asked, that ends in a delta link on its own origin unless
 * another link is handed out, and the items' content through a redirect to another origin; every request is recorded.
 */
public final class GraphDouble extends WireMockDouble {
    private static final String TOKEN_PATH = "/([^/]+)/oauth2/v2.0/token";
    private static final Pattern TOKEN = Pattern.compile(TOKEN_PATH);
    private static final String DELTA_PATH = "/drives/([^/]+)/root/delta";
    private static final Pattern DELTA = Pattern.compile(DELTA_PATH);
    private static final String CONTENT_PATH = "/drives/([^/]+)/items/([^/]+)/content";
    private static final Pattern CONTENT = Pattern.compile(CONTENT_PATH);
    private static final String SKIP_TOKEN = "$skiptoken";

    private final String driveId;
    private List<JsonNode> items = List.of();
    private @Nullable String handedOutDeltaLink;
    private int deltaPageSize = Integer.MAX_VALUE;

    /** One token request as it reached Entra: the tenant of its path and the grant type of its form. */
    public record TokenRequest(@NotNull String tenant, @NotNull String grantType) {
    }

    /** One download as it reached Graph: the drive and the item whose content it read. */
    public record Download(@NotNull String driveId, @NotNull String itemId) {
    }

    /** Serves the drive, whose delta enumeration lists nothing until its items are given. */
    public GraphDouble(@NotNull String driveId) {
        this(DYNAMIC_PORT, driveId);
    }

    /** Serves the drive on the port, for a stack whose services reach Entra and Graph at a fixed address. */
    public GraphDouble(int port, @NotNull String driveId) {
        super(port);
        this.driveId = driveId;
        server.stubFor(post(urlPathMatching(TOKEN_PATH)).willReturn(okJson("""
                {"access_token": "smoke-graph-token", "token_type": "Bearer", "expires_in": 3600}""")));
        stubDelta();
    }

    /** Sets the items, in Graph's shape, that every delta enumeration of the drive lists from now on. */
    public void listItems(@NotNull List<JsonNode> driveItems) {
        items = List.copyOf(driveItems);
        stubDelta();
    }

    /** Splits every delta enumeration from now on into pages of the size, each but the last ending in an {@code @odata.nextLink}. */
    public void pageDeltaBy(int pageSize) {
        deltaPageSize = pageSize;
        stubDelta();
    }

    /** Serves the item's content through Graph's redirect to a pre-authenticated download URL on another origin. */
    public void serveContent(@NotNull String itemId, byte @NotNull [] content) {
        serveRedirected("/drives/%s/items/%s/content".formatted(driveId, itemId), ok().withBody(content));
    }

    /** Ends every enumeration from now on in this delta link, or in the double's own one again when it is {@code null}. */
    public void handOutDeltaLink(@Nullable String deltaLink) {
        handedOutDeltaLink = deltaLink;
        stubDelta();
    }

    /** The delta link the double hands out on its own origin. */
    public @NotNull String ownDeltaLink() {
        return "%s/drives/%s/root/delta?token=smoke-delta-1".formatted(answerBaseUrl(), driveId);
    }

    public @NotNull List<TokenRequest> tokenRequests() {
        return requests(postRequestedFor(urlPathMatching(TOKEN_PATH))).stream().map(GraphDouble::tokenRequestOf).toList();
    }

    /** The drive of every delta request that reached the double, in the order they arrived. */
    public @NotNull List<String> deltaDrives() {
        return requests(getRequestedFor(urlPathMatching(DELTA_PATH))).stream().map(request -> matched(DELTA, request).group(1)).toList();
    }

    public @NotNull List<Download> downloads() {
        return requests(getRequestedFor(urlPathMatching(CONTENT_PATH))).stream().map(request -> {
            var matcher = matched(CONTENT, request);
            return new Download(matcher.group(1), matcher.group(2));
        }).toList();
    }

    private void stubDelta() {
        var pages = items.isEmpty() ? List.of(List.<JsonNode>of()) : Lists.partition(items, deltaPageSize);
        for (int index = 0; index < pages.size(); index++) {
            var page = instance.objectNode();
            page.putArray("value").addAll(pages.get(index));
            if (index + 1 < pages.size()) {
                page.put("@odata.nextLink",
                        "%s/drives/%s/root/delta?%s=page-%d".formatted(answerBaseUrl(), driveId, SKIP_TOKEN, index + 1));
            } else {
                page.put("@odata.deltaLink", handedOutDeltaLink != null ? handedOutDeltaLink : ownDeltaLink());
            }
            var skipToken = index == 0 ? absent() : equalTo("page-%d".formatted(index));
            server.stubFor(get(urlPathEqualTo("/drives/%s/root/delta".formatted(driveId))).withQueryParam(SKIP_TOKEN, skipToken)
                    .willReturn(okJson(page.toString())));
        }
    }

    private static TokenRequest tokenRequestOf(LoggedRequest request) {
        var form = Arrays.stream(request.getBodyAsString().split("&"))
                .map(field -> field.split("=", 2))
                .collect(toMap(field -> URLDecoder.decode(field[0], UTF_8),
                        field -> URLDecoder.decode(field.length > 1 ? field[1] : "", UTF_8), (first, _) -> first));
        return new TokenRequest(matched(TOKEN, request).group(1), form.getOrDefault("grant_type", ""));
    }

    private static Matcher matched(Pattern pattern, LoggedRequest request) {
        var matcher = pattern.matcher(request.getUrl().split("\\?", 2)[0]);
        if (!matcher.matches()) {
            throw new IllegalStateException("Unexpected URL: %s".formatted(request.getUrl()));
        }
        return matcher;
    }
}
