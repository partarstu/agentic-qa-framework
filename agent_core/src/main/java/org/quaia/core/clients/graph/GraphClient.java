// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import io.javalin.http.ContentType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.SharePointSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static io.javalin.http.Header.AUTHORIZATION;
import static io.javalin.http.Header.CONTENT_TYPE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Map.entry;
import static org.quaia.core.clients.HttpCalls.bearerAuthorization;
import static org.quaia.core.clients.HttpCalls.download;
import static org.quaia.core.clients.HttpCalls.formEncoded;
import static org.quaia.core.clients.HttpCalls.isSameOrigin;
import static org.quaia.core.clients.HttpCalls.pathSegment;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.core.clients.HttpCalls.sendReturningAnyStatus;

/**
 * Reads the drives of SharePoint document libraries through Microsoft Graph with an app-only token of the client credentials grant,
 * which it caches until five minutes before it expires; it is thread-safe and meant to live for one sync run.
 */
public final class GraphClient {
    private static final Logger LOG = LoggerFactory.getLogger(GraphClient.class);
    static final RetryPolicy RETRY_POLICY = new RetryPolicy(4, 1_000, 0, 2, 32_000, 0);
    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 502, 503, 504);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration TOKEN_RENEWAL_MARGIN = Duration.ofMinutes(5);
    private static final long DEFAULT_TOKEN_LIFETIME_SECONDS = 3600;
    private static final BigInteger MAX_TOKEN_LIFETIME_SECONDS = BigInteger.valueOf(Duration.ofDays(36_500).toSeconds());
    private static final int MAX_LIFETIME_TEXT_LENGTH = 32;
    private static final String ACCESS_TOKEN = "access_token";
    private static final String PARENT_REFERENCE = "parentReference";
    private static final String FILE = "file";
    private static final String GRAPH_SCOPE = "https://graph.microsoft.com/.default";
    private static final String FORM_MEDIA_TYPE = "application/x-www-form-urlencoded";
    private static final int OK = 200;
    private static final int GONE = 410;
    private static final String DRIVE_ID_SUB_DELIMITERS = "!";

    private final String graphBaseUrl;
    private final String tokenUrl;
    private final TokenRequest tokenRequest;
    private final HttpCallPolicy callPolicy;
    private final HttpCallPolicy tokenPolicy;
    private @Nullable String token;
    private long tokenRenewalNanos;

    private record TokenRequest(@NotNull String clientId, @NotNull String clientSecret) {
        String formBody() {
            return formEncoded(List.of(entry("grant_type", "client_credentials"), entry("client_id", clientId),
                    entry("client_secret", clientSecret), entry("scope", GRAPH_SCOPE)));
        }

        @Override
        public @NotNull String toString() {
            return "TokenRequest[clientId=%s]".formatted(clientId);
        }
    }

    /**
     * Creates a client for the configured tenant.
     *
     * @throws IllegalStateException if the tenant id, the client id or the client secret is not configured
     */
    public GraphClient(@NotNull SharePointSettings settings) {
        this(settings, RETRY_POLICY);
    }

    GraphClient(@NotNull SharePointSettings settings, @NotNull RetryPolicy retryPolicy) {
        var tenantId = settings.tenantId();
        var clientId = settings.clientId();
        var clientSecret = settings.clientSecret();
        var missing = Stream.of(Map.entry("TENANT_ID", tenantId), Map.entry("CLIENT_ID", clientId),
                        Map.entry("CLIENT_SECRET", clientSecret))
                .filter(setting -> setting.getValue().isEmpty())
                .map(Map.Entry::getKey)
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("SharePoint access requires SHAREPOINT_%s to be set.".formatted(String.join(", SHAREPOINT_",
                    missing)));
        }
        this.graphBaseUrl = settings.graphBaseUrl();
        this.tokenUrl = "%s/%s/oauth2/v2.0/token".formatted(settings.authorityUrl(), tenantId.orElseThrow());
        this.tokenRequest = new TokenRequest(clientId.orElseThrow(), clientSecret.orElseThrow());
        this.callPolicy = new HttpCallPolicy("Microsoft Graph", retryPolicy, RETRYABLE_STATUS_CODES, true).followingRedirects();
        // Repeated only when the request timed out or could not connect, as on a Cloud Run job whose VPC egress is not ready yet.
        this.tokenPolicy = new HttpCallPolicy("Microsoft Entra", retryPolicy, Set.of(), false);
    }

    /**
     * Reads one page of the drive's delta enumeration: from the link when one is given (a stored delta link or the next link of the
     * previous page), else from the drive's root, which enumerates it fully.
     *
     * @throws DeltaResyncRequiredException if the link does not target the configured Graph origin, which is then never requested, or
     *                                      Graph answered 410 because the link expired
     * @throws HttpCallException            if the read failed otherwise
     * @throws IllegalStateException        if no token could be acquired
     */
    public @NotNull DeltaPage deltaPage(@NotNull String driveId, @Nullable String link) {
        boolean followsLink = link != null && !link.isEmpty();
        if (followsLink && !isOnGraphOrigin(link)) {
            throw new DeltaResyncRequiredException(
                    "The stored delta link for drive %s does not target the configured Graph origin.".formatted(driveId));
        }
        var url = followsLink ? link : "%s/drives/%s/root/delta".formatted(graphBaseUrl, graphId(driveId));
        try {
            var request = request(url, TIMEOUT).header(AUTHORIZATION, bearerAuthorization(accessToken())).GET().build();
            return toDeltaPage(readJson(send(request, callPolicy).body(), JsonNode.class));
        } catch (HttpCallException e) {
            if (e.statusCode().orElse(0) == GONE) {
                throw new DeltaResyncRequiredException("The delta link for drive %s expired (410 Gone).".formatted(driveId), e);
            }
            throw e;
        }
    }

    /**
     * Downloads at most the given number of bytes of a drive item's content, following Graph's redirect to the pre-authenticated
     * download URL without the token.
     *
     * @throws HttpCallException     if the download failed or stalled
     * @throws IllegalStateException if no token could be acquired
     */
    public byte @NotNull [] downloadItem(@NotNull String driveId, @NotNull String itemId, int maxBytes) {
        var url = "%s/drives/%s/items/%s/content".formatted(graphBaseUrl, graphId(driveId), graphId(itemId));
        return download(url, Map.of(AUTHORIZATION, bearerAuthorization(accessToken())), TIMEOUT, maxBytes, callPolicy);
    }

    private boolean isOnGraphOrigin(String link) {
        try {
            return isSameOrigin(URI.create(link), URI.create(graphBaseUrl));
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private static String graphId(String id) {
        return pathSegment(id, DRIVE_ID_SUB_DELIMITERS);
    }

    private static DeltaPage toDeltaPage(JsonNode answer) {
        var items = answer.path("value").valueStream().map(GraphClient::toDriveItem).toList();
        return new DeltaPage(items, textOf(answer, "@odata.nextLink"), textOf(answer, "@odata.deltaLink"));
    }

    private static DriveItem toDriveItem(JsonNode item) {
        var id = textOf(item, "id");
        if (id == null) {
            throw new IllegalStateException("Microsoft Graph listed a drive item without an id");
        }
        var parent = item.path(PARENT_REFERENCE);
        return new DriveItem(id, item.path("name").asText(""), item.path("size").asLong(0), textOf(item, "cTag"), textOf(item, "eTag"),
                textOf(item.path(FILE), "mimeType"), item.has(FILE), item.has("folder"), item.has("deleted"), item.has("root"),
                textOf(parent, "id"), textOf(parent, "driveId"));
    }

    private static @Nullable String textOf(JsonNode node, String field) {
        var value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private synchronized String accessToken() {
        if (token == null || System.nanoTime() - tokenRenewalNanos >= 0) {
            var answer = requestToken();
            var lifetime = Duration.ofSeconds(lifetimeSecondsOf(answer));
            token = answer.path(ACCESS_TOKEN).textValue();
            tokenRenewalNanos = System.nanoTime() + lifetime.minus(TOKEN_RENEWAL_MARGIN).toNanos();
            LOG.debug("Acquired a Microsoft Graph token");
        }
        return token;
    }

    private JsonNode requestToken() {
        var request = request(tokenUrl, TIMEOUT).header(CONTENT_TYPE, FORM_MEDIA_TYPE)
                .POST(BodyPublishers.ofString(tokenRequest.formBody(), UTF_8))
                .build();
        var response = sendReturningAnyStatus(request, tokenPolicy);
        var answer = isJson(response) ? readJson(response.body(), JsonNode.class) : MissingNode.getInstance();
        if (response.statusCode() != OK || !answer.path(ACCESS_TOKEN).isTextual()) {
            var reason = answer.path("error_description").asText("");
            throw new IllegalStateException("SharePoint token acquisition failed: %s".formatted(
                    reason.isEmpty() ? "HTTP %d".formatted(response.statusCode()) : reason));
        }
        return answer;
    }

    private static boolean isJson(HttpResponse<String> response) {
        return response.headers().firstValue(CONTENT_TYPE).orElse("").startsWith(ContentType.JSON);
    }

    // A lifetime given as text must be an integer, a fractional number is cut to its whole seconds, and the bound keeps the renewal
    // deadline from overflowing.
    private static long lifetimeSecondsOf(JsonNode answer) {
        var expiresIn = answer.get("expires_in");
        if (expiresIn == null) {
            return DEFAULT_TOKEN_LIFETIME_SECONDS;
        }
        var seconds = expiresIn.isNumber() ? expiresIn.decimalValue().toBigInteger() : integerTextOf(expiresIn);
        return seconds.max(MAX_TOKEN_LIFETIME_SECONDS.negate()).min(MAX_TOKEN_LIFETIME_SECONDS).longValueExact();
    }

    private static BigInteger integerTextOf(JsonNode expiresIn) {
        var invalidLifetime = "SharePoint token acquisition failed: the answer states no valid lifetime: %s".formatted(expiresIn);
        if (!expiresIn.isTextual() || expiresIn.textValue().length() > MAX_LIFETIME_TEXT_LENGTH) {
            throw new IllegalStateException(invalidLifetime);
        }
        try {
            return new BigInteger(expiresIn.textValue().strip());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(invalidLifetime, e);
        }
    }

    /**
     * One page of a drive's delta enumeration: its items, and the link of the next page or, on the last page, the delta link that a later
     * enumeration starts from.
     */
    public record DeltaPage(@NotNull List<DriveItem> items, @Nullable String nextLink, @Nullable String deltaLink) {
        public DeltaPage {
            items = List.copyOf(items);
        }
    }

    /** A delta link that expired or does not target the Graph origin, so that the drive has to be enumerated again from its root. */
    public static final class DeltaResyncRequiredException extends RuntimeException {
        DeltaResyncRequiredException(@NotNull String message) {
            super(message);
        }

        DeltaResyncRequiredException(@NotNull String message, @NotNull Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * A file or folder of a drive as a delta page lists it; each {@code has} component says whether the item carries that facet, with
     * whatever value.
     *
     * @param name     the name, empty when the item states none
     * @param size     the size in bytes, 0 when the item states none
     * @param cTag     the tag that changes with the content
     * @param eTag     the tag that changes with the content or the metadata
     * @param mimeType the media type of the file facet
     */
    public record DriveItem(@NotNull String id, @NotNull String name, long size, @Nullable String cTag, @Nullable String eTag,
                            @Nullable String mimeType, boolean hasFile, boolean hasFolder, boolean hasDeleted, boolean hasRoot,
                            @Nullable String parentId, @Nullable String parentDriveId) {
    }
}
