// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync.confluence;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.confluence.ConfluenceClient;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluenceAttachment;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluencePage;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.sync.ContentHash;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.rag.content.PageChunker;
import org.quaia.rag.content.PageMarkdown;
import org.quaia.rag.sync.ConfluenceSync.ConfluenceListing;
import org.quaia.rag.sync.DocumentWrites;
import org.quaia.rag.sync.ItemOutcome;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static com.google.common.base.Strings.isNullOrEmpty;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.ATTACHMENT;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.PAGE_BODY;
import static org.quaia.core.clients.vector.sync.ContentHash.INGESTION_SCHEMA_VERSION;
import static org.quaia.rag.sync.ConfluenceSync.ConfluenceListing.pageKey;
import static org.quaia.rag.sync.ItemOutcome.PROCESSED;
import static org.quaia.rag.sync.ItemOutcome.UNCHANGED;

/** Syncs the bodies of the pages of one space: unchanged bodies are recognised by their fingerprint, changed ones chunked and stored. */
public final class ConfluencePages {
    private static final Logger LOG = LoggerFactory.getLogger(ConfluencePages.class);
    static final String PAGE_URL = "pageUrl";

    private final String spaceKey;
    private final ConfluenceClient client;
    private final DocumentWrites writes;
    private final int characterBudget;

    public ConfluencePages(@NotNull String spaceKey, @NotNull ConfluenceClient client, @NotNull DocumentWrites writes,
                           int characterBudget) {
        this.spaceKey = spaceKey;
        this.client = client;
        this.writes = writes;
        this.characterBudget = characterBudget;
    }

    /**
     * Syncs the page's body: an unchanged version, schema and title skips it without a fetch, unless only its link changed; a new or
     * changed body whose text is the same keeps its stored points; any other body is chunked and replaces the stored parts.
     *
     * @param stored the page body's fingerprint, if one is stored
     * @throws LockLostException if another request took the lock over before a write
     */
    public @NotNull ItemOutcome sync(@NotNull ConfluencePage page, @Nullable ConfluenceFingerprint stored) {
        var itemKey = pageKey(page.id());
        if (stored != null) {
            if (isUnchanged(stored, page)) {
                if (linkChanged(stored, page)) {
                    updateLinkOnly(itemKey, page, stored);
                    return PROCESSED;
                }
                LOG.debug("Skipping {} in {}: version unchanged ({}).", itemKey, spaceKey, page.version());
                return UNCHANGED;
            }
            LOG.info("Version or title changed for {} in {}: {} -> {}.", itemKey, spaceKey, stored.version(), page.version());
        }
        var pageWithBody = page.storageBody() == null ? client.page(page.id()) : Optional.of(page);
        if (pageWithBody.isEmpty()) {
            LOG.info("Page {} disappeared before its body was fetched; skipping.", itemKey);
            return UNCHANGED;
        }
        return syncBody(itemKey, pageWithBody.get(), stored);
    }

    private ItemOutcome syncBody(String itemKey, ConfluencePage page, @Nullable ConfluenceFingerprint stored) {
        var title = requireNonNullElse(page.title(), "");
        var markdown = PageMarkdown.render(requireNonNullElse(page.storageBody(), ""), title);
        var contentHash = ContentHash.of(markdown, String.valueOf(INGESTION_SCHEMA_VERSION));
        if (stored != null && contentHash.equals(stored.contentHash())) {
            boolean linkChanged = linkChanged(stored, page);
            if (linkChanged) {
                writes.setPayload(pageUrlField(page), stored.storedPointIds());
            }
            writes.saveFingerprint(itemKey, ConfluenceFingerprint.ofPageBody(page, contentHash, stored.storedPointIds()));
            return ItemOutcome.processedIf(linkChanged);
        }
        var parts = partsOf(page, title, markdown);
        var previousPointIds = stored == null ? List.<PointId>of() : stored.storedPointIds();
        var pointIds = parts.stream().map(Part::pointId).toList();
        writes.replaceParts(itemKey, parts, previousPointIds, ConfluenceFingerprint.ofPageBody(page, contentHash, pointIds));
        LOG.info("Ingested {} chunk(s) of {} in space {}.", parts.size(), itemKey, spaceKey);
        return PROCESSED;
    }

    private List<Part> partsOf(ConfluencePage page, String title, String markdown) {
        var pageUrl = pageUrl(client, page);
        return PageChunker.chunk(markdown, title, characterBudget).stream()
                .map(chunk -> new Part(DocumentSource.CONFLUENCE, spaceKey, page.id(), title, null, null, null, pageUrl, null, null, null,
                        PAGE_BODY, title, chunk.breadcrumb(), chunk.content(), null, null, chunk.index(), null))
                .toList();
    }

    private void updateLinkOnly(String itemKey, ConfluencePage page, ConfluenceFingerprint stored) {
        writes.setPayload(pageUrlField(page), stored.storedPointIds());
        writes.saveFingerprint(itemKey, stored.withWebui(page.webUiLink()));
        LOG.info("Updated the link of {} in {} without re-embedding.", itemKey, writes.scope());
    }

    private Map<String, Object> pageUrlField(ConfluencePage page) {
        var fields = new HashMap<String, Object>();
        fields.put(PAGE_URL, pageUrl(client, page));
        return fields;
    }

    private static boolean isUnchanged(ConfluenceFingerprint stored, ConfluencePage page) {
        return Objects.equals(stored.version(), page.version()) && stored.hasCurrentSchema()
                && Objects.equals(stored.title(), page.title());
    }

    private static boolean linkChanged(ConfluenceFingerprint stored, ConfluencePage page) {
        return !Objects.equals(stored.webui(), page.webUiLink());
    }

    /** The absolute link of the page in the web interface; none when the API lists no link for it. */
    static @Nullable String pageUrl(@NotNull ConfluenceClient client, @NotNull ConfluencePage page) {
        return isNullOrEmpty(page.webUiLink()) ? null : client.webUrl(page.webUiLink());
    }

    /**
     * The stored fingerprint of a page body or an attachment, by which a run recognises an unchanged item; the attachment fields are left
     * out of a page body's fingerprint.
     *
     * @param version   the version of the page body or the attachment
     * @param title     the title of the page, or of the attachment's page
     * @param webui     the page's link relative to the site's {@code /wiki} path
     * @param itemKind  {@code page_body} or {@code attachment}
     * @param pointIds  the points the item's parts are stored under
     */
    public record ConfluenceFingerprint(@Nullable Integer version, @Nullable String contentHash, @Nullable Integer schemaVersion,
                                        @Nullable String pageId, @Nullable String title, @Nullable String webui,
                                        @JsonInclude(NON_NULL) @Nullable String attachmentId,
                                        @JsonInclude(NON_NULL) @Nullable String attachmentName,
                                        @JsonInclude(NON_NULL) @Nullable String mediaType, @Nullable String itemKind,
                                        @Nullable List<PointId> pointIds) {

        static @NotNull ConfluenceFingerprint ofPageBody(@NotNull ConfluencePage page, @NotNull String contentHash,
                                                         @NotNull List<PointId> pointIds) {
            return new ConfluenceFingerprint(page.version(), contentHash, INGESTION_SCHEMA_VERSION, page.id(),
                    requireNonNullElse(page.title(), ""), page.webUiLink(), null, null, null, PAGE_BODY.payloadValue(), pointIds);
        }

        static @NotNull ConfluenceFingerprint ofAttachment(@NotNull ConfluenceAttachment attachment, @NotNull ConfluencePage page,
                                                           @NotNull String contentHash, @NotNull List<PointId> pointIds) {
            return new ConfluenceFingerprint(attachment.version(), contentHash, INGESTION_SCHEMA_VERSION, page.id(),
                    requireNonNullElse(page.title(), ""), page.webUiLink(), attachment.id(), requireNonNullElse(attachment.title(), ""),
                    attachment.mediaType(), ATTACHMENT.payloadValue(), pointIds);
        }

        /** The points the item's parts are stored under; none when the fingerprint names none. */
        public @NotNull List<PointId> storedPointIds() {
            return requireNonNullElse(pointIds, List.of());
        }

        /** Whether the fingerprint names at least one stored point. */
        public boolean hasPoints() {
            return !storedPointIds().isEmpty();
        }

        boolean hasCurrentSchema() {
            return Objects.equals(schemaVersion, INGESTION_SCHEMA_VERSION);
        }

        /** The same fingerprint with another page link. */
        @NotNull ConfluenceFingerprint withWebui(@Nullable String newWebui) {
            return new ConfluenceFingerprint(version, contentHash, schemaVersion, pageId, title, newWebui, attachmentId, attachmentName,
                    mediaType, itemKind, pointIds);
        }
    }
}
