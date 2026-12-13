// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.confluence;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.config.ConfluenceSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;

import java.net.URLDecoder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static io.javalin.http.Header.AUTHORIZATION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNullElse;
import static java.util.Map.entry;
import static org.quaia.core.clients.HttpCalls.basicAuthorization;
import static org.quaia.core.clients.HttpCalls.download;
import static org.quaia.core.clients.HttpCalls.formEncoded;
import static org.quaia.core.clients.HttpCalls.pathSegment;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;

/**
 * Reads the spaces, pages and attachments of Confluence Cloud through its REST API v2 with basic authentication, repeating a call that
 * was throttled, failed on the server's side or timed out.
 */
public final class ConfluenceClient {
    private static final String SERVICE_NAME = "Confluence";
    private static final String MISSING_SETTINGS =
            "Confluence configuration is missing (CONFLUENCE_URL, CONFLUENCE_USERNAME or CONFLUENCE_API_TOKEN).";
    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 500, 502, 503, 504);
    private static final Duration FIRST_RETRY_DELAY = Duration.ofSeconds(1);
    private static final double BACKOFF_MULTIPLIER = 2;
    private static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(30);
    private static final String WIKI_PATH = "/wiki";
    private static final String API_PATH = "/wiki/api/v2";
    private static final String CURSOR = "cursor";
    private static final String CURRENT_STATUS = "current";
    private static final int NOT_FOUND = 404;

    private final String siteUrl;
    private final String authorization;
    private final Duration timeout;
    private final int listPageSize;
    private final int attempts;
    private final HttpCallPolicy callPolicy;

    /**
     * Creates a client for the configured Confluence site.
     *
     * @throws IllegalStateException if the site URL, the user name or the API token is not configured
     */
    public ConfluenceClient(@NotNull ConfluenceSettings settings) {
        this(settings, FIRST_RETRY_DELAY);
    }

    ConfluenceClient(@NotNull ConfluenceSettings settings, @NotNull Duration firstRetryDelay) {
        var siteUrl = settings.url();
        var username = settings.username();
        var apiToken = settings.apiToken();
        if (siteUrl.isEmpty() || username.isEmpty() || apiToken.isEmpty()) {
            throw new IllegalStateException(MISSING_SETTINGS);
        }
        this.siteUrl = siteUrl.get().replaceFirst("/+$", "");
        this.authorization = basicAuthorization(username.get(), apiToken.get());
        this.timeout = settings.timeout();
        this.listPageSize = settings.listPageSize();
        this.attempts = settings.maxRetries();
        this.callPolicy = new HttpCallPolicy(SERVICE_NAME, retryPolicy(attempts, firstRetryDelay), RETRYABLE_STATUS_CODES, true)
                .followingRedirects();
    }

    // The delay doubles from the first one up to the cap, which also bounds a delay the service asks for in Retry-After.
    static @NotNull RetryPolicy retryPolicy(int attempts, @NotNull Duration firstRetryDelay) {
        return new RetryPolicy(Math.max(attempts - 1, 0), firstRetryDelay.toMillis(), 0, BACKOFF_MULTIPLIER, MAX_RETRY_DELAY.toMillis(), 0);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Links(@Nullable String next, @Nullable String webui) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Version(@Nullable Integer number) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Storage(@Nullable String value) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Body(@Nullable Storage storage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ListedSpace(@Nullable String id, @Nullable String key) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ListedPage(@Nullable String id, @Nullable String title, @Nullable String spaceId, @Nullable Version version,
                              @JsonProperty("_links") @Nullable Links links, @Nullable Body body) {
        ConfluencePage toPage() {
            var storage = body == null ? null : body.storage();
            return new ConfluencePage(requireId(id, "a page"), title, spaceId, version == null ? null : version.number(),
                    links == null ? null : links.webui(), storage == null ? null : storage.value());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ListedAttachment(@Nullable String id, @Nullable String title, @Nullable String mediaType, @Nullable Long fileSize,
                                    @Nullable Version version, @Nullable String downloadLink) {
        ConfluenceAttachment toAttachment() {
            return new ConfluenceAttachment(requireId(id, "an attachment"), title, mediaType, fileSize,
                    version == null ? null : version.number(), downloadLink);
        }
    }

    private interface ResultPage<T> {
        @Nullable List<T> results();

        @Nullable Links links();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SpaceResults(@Nullable List<ListedSpace> results, @JsonProperty("_links") @Nullable Links links)
            implements ResultPage<ListedSpace> {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PageResults(@Nullable List<ListedPage> results, @JsonProperty("_links") @Nullable Links links)
            implements ResultPage<ListedPage> {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AttachmentResults(@Nullable List<ListedAttachment> results, @JsonProperty("_links") @Nullable Links links)
            implements ResultPage<ListedAttachment> {
    }

    /**
     * Resolves the key of a space, a personal {@code ~} key included, to the space's id.
     *
     * @throws NoSuchElementException if Confluence lists no space with that key
     * @throws IllegalStateException  if Confluence lists the space without its id
     * @throws HttpCallException      if the listing failed
     */
    public @NotNull String spaceId(@NotNull String spaceKey) {
        return listAll("/spaces", List.of(entry("keys", spaceKey)), SpaceResults.class, Function.identity()).stream()
                .filter(space -> spaceKey.equals(space.key()))
                .map(space -> requireId(space.id(), "a space"))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("No Confluence space found for key '%s'.".formatted(spaceKey)));
    }

    /**
     * Lists every current page of the space without its body.
     *
     * @throws HttpCallException     if a listing call failed
     * @throws IllegalStateException if Confluence lists a page without its id
     */
    public @NotNull List<ConfluencePage> pagesInSpace(@NotNull String spaceId) {
        var parameters = List.of(entry("limit", String.valueOf(listPageSize)), entry("status", CURRENT_STATUS));
        return listAll("/spaces/%s/pages".formatted(pathSegment(spaceId)), parameters, PageResults.class, ListedPage::toPage);
    }

    /**
     * Reads the page with its body in the storage format; empty when the page no longer exists.
     *
     * @throws HttpCallException     if the read failed with another status than 404
     * @throws IllegalStateException if Confluence returns the page without its id
     */
    public @NotNull Optional<ConfluencePage> page(@NotNull String pageId) {
        try {
            var bodyFormat = entry("body-format", "storage");
            return Optional.of(get("/pages/%s".formatted(pathSegment(pageId)), List.of(bodyFormat), ListedPage.class).toPage());
        } catch (HttpCallException e) {
            if (e.statusCode().orElse(0) == NOT_FOUND) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * Lists the current attachments of the page, oldest first.
     *
     * @throws HttpCallException     if a listing call failed
     * @throws IllegalStateException if Confluence lists an attachment without its id
     */
    public @NotNull List<ConfluenceAttachment> pageAttachments(@NotNull String pageId) {
        var parameters = List.of(entry("limit", String.valueOf(listPageSize)), entry("status", CURRENT_STATUS),
                entry("sort", "created-date"));
        return listAll("/pages/%s/attachments".formatted(pathSegment(pageId)), parameters, AttachmentResults.class,
                ListedAttachment::toAttachment);
    }

    /**
     * Downloads at most the given number of bytes of an attachment through its listed download link, which is resolved against the
     * site's {@code /wiki} path unless it already starts with it; a redirect to another origin is followed without the credentials.
     *
     * @throws HttpCallException if the download failed or stalled
     */
    public byte @NotNull [] downloadAttachment(@NotNull String downloadLink, int maxBytes) {
        requireAttempts("Attachment download");
        var wikiLink = downloadLink.startsWith(WIKI_PATH) ? downloadLink : "%s%s".formatted(WIKI_PATH, downloadLink);
        return download("%s%s".formatted(siteUrl, wikiLink), Map.of(AUTHORIZATION, authorization), timeout, maxBytes, callPolicy);
    }

    /** The absolute link of a page in the web interface, from the link the API lists relative to the site's {@code /wiki} path. */
    public @NotNull String webUrl(@NotNull String webUiLink) {
        return "%s%s%s".formatted(siteUrl, WIKI_PATH, webUiLink);
    }

    private <T, R> List<R> listAll(String path, List<Map.Entry<String, String>> parameters, Class<? extends ResultPage<T>> pageType,
                                   Function<T, R> mapper) {
        var results = new ArrayList<R>();
        Optional<String> cursor = Optional.empty();
        do {
            var pageParameters = new ArrayList<>(parameters);
            cursor.ifPresent(value -> pageParameters.add(entry(CURSOR, value)));
            var page = get(path, pageParameters, pageType);
            for (var result : requireNonNullElse(page.results(), List.<T>of())) {
                results.add(mapper.apply(result));
            }
            cursor = nextCursor(page.links());
        } while (cursor.isPresent());
        return List.copyOf(results);
    }

    private <T> T get(String path, List<Map.Entry<String, String>> parameters, Class<T> type) {
        requireAttempts("Confluence request to %s".formatted(path));
        var url = "%s%s%s?%s".formatted(siteUrl, API_PATH, path, formEncoded(parameters));
        var request = request(url, timeout).header(AUTHORIZATION, authorization).GET().build();
        return readJson(send(request, callPolicy).body(), type);
    }

    private static String requireId(@Nullable String id, String item) {
        if (id == null) {
            throw new IllegalStateException("Confluence returned %s without an id".formatted(item));
        }
        return id;
    }

    private void requireAttempts(String description) {
        if (attempts < 1) {
            throw new IllegalStateException("%s failed after %d attempts.".formatted(description, attempts));
        }
    }

    // The next link is relative and carries the cursor as one of its query parameters; an empty cursor ends the listing as none does.
    private static Optional<String> nextCursor(@Nullable Links links) {
        var next = links == null ? null : links.next();
        if (next == null || next.indexOf('?') < 0) {
            return Optional.empty();
        }
        var query = next.substring(next.indexOf('?') + 1).split("#", 2)[0];
        for (var parameter : query.split("&")) {
            var nameAndValue = parameter.split("=", 2);
            if (URLDecoder.decode(nameAndValue[0], UTF_8).equals(CURSOR)) {
                var cursor = nameAndValue.length > 1 ? URLDecoder.decode(nameAndValue[1], UTF_8) : "";
                return cursor.isEmpty() ? Optional.empty() : Optional.of(cursor);
            }
        }
        return Optional.empty();
    }

    /**
     * An attachment of a Confluence page as the API lists it.
     *
     * @param fileSize     the size in bytes the listing states, which the downloaded content may exceed
     * @param downloadLink the link of the content, relative to the site's {@code /wiki} path or already starting with it
     */
    public record ConfluenceAttachment(@NotNull String id, @Nullable String title, @Nullable String mediaType, @Nullable Long fileSize,
                                       @Nullable Integer version, @Nullable String downloadLink) {
    }

    /**
     * A Confluence page as the API lists or reads it; the storage body is present only when the page was read with it.
     *
     * @param webUiLink the link of the page in the web interface, relative to the site's {@code /wiki} path
     */
    public record ConfluencePage(@NotNull String id, @Nullable String title, @Nullable String spaceId, @Nullable Integer version,
                                 @Nullable String webUiLink, @Nullable String storageBody) {
    }
}
