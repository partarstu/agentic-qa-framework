// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync.confluence;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.confluence.ConfluenceClient;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluenceAttachment;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluencePage;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.sync.ContentHash;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.quaia.rag.extraction.DocumentExtractor.ProtectedDocumentException;
import org.quaia.rag.sync.AttachmentParts;
import org.quaia.rag.sync.AttachmentParts.Identity;
import org.quaia.rag.sync.ConfluenceSync.ConfluenceListing;
import org.quaia.rag.sync.DocumentWrites;
import org.quaia.rag.sync.ItemAdmission;
import org.quaia.rag.sync.ItemAdmission.Admitted;
import org.quaia.rag.sync.ItemAdmission.TooLarge;
import org.quaia.rag.sync.ItemAdmission.UnsupportedType;
import org.quaia.rag.sync.ItemOutcome;
import org.quaia.rag.sync.confluence.ConfluencePages.ConfluenceFingerprint;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.google.common.base.Strings.isNullOrEmpty;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.clients.vector.sync.ContentHash.INGESTION_SCHEMA_VERSION;
import static org.quaia.rag.sync.ItemOutcome.PROCESSED;
import static org.quaia.rag.sync.ItemOutcome.SKIPPED;
import static org.quaia.rag.sync.ItemOutcome.UNCHANGED;
import static org.quaia.rag.sync.confluence.ConfluencePages.PAGE_URL;
import static org.quaia.rag.sync.confluence.ConfluencePages.pageUrl;

/**
 * Syncs the attachments of the pages of one space: unchanged ones are recognised by their fingerprint, the others downloaded, extracted
 * and stored as the parts of their pages, unless their type or size rules them out.
 */
public final class ConfluenceAttachments {
    private static final Logger LOG = LoggerFactory.getLogger(ConfluenceAttachments.class);
    private static final String PAGE_ID = "pageId";
    private static final String MEDIA_TYPE = "mediaType";

    private final String spaceKey;
    private final ConfluenceClient client;
    private final DocumentWrites writes;
    private final DocumentExtractor extractor;
    private final ItemAdmission admission;
    private final int characterBudget;

    public ConfluenceAttachments(@NotNull String spaceKey, @NotNull ConfluenceClient client, @NotNull DocumentWrites writes,
                                 @NotNull DocumentExtractor extractor, @NotNull RagSyncConfig config) {
        this.spaceKey = spaceKey;
        this.client = client;
        this.writes = writes;
        this.extractor = extractor;
        this.admission = new ItemAdmission(extractor, config.getMaxAttachmentBytes());
        this.characterBudget = config.getChunkCharacterBudget();
    }

    /**
     * Syncs the attachment of the page: an unchanged version, schema, page title and attachment name skips it without a download,
     * unless only its page or media type changed; one of a type or size that cannot be ingested is skipped; content that hashes as
     * stored keeps its points; any other content is extracted and replaces the stored parts.
     *
     * @param stored the attachment's fingerprint, if one is stored
     * @throws IllegalStateException if the attachment has no download link
     * @throws LockLostException     if another request took the lock over before a write
     */
    public @NotNull ItemOutcome sync(@NotNull ConfluenceAttachment attachment, @NotNull ConfluencePage page,
                                     @Nullable ConfluenceFingerprint stored) {
        var itemKey = new ConfluenceListing.Attachment(attachment, page).key();
        if (stored != null) {
            if (isUnchanged(stored, attachment, page)) {
                if (metadataChanged(stored, attachment, page)) {
                    updateMetadataOnly(itemKey, attachment, page, stored);
                    return PROCESSED;
                }
                LOG.debug("Skipping {} in {}: version unchanged ({}).", itemKey, spaceKey, attachment.version());
                return UNCHANGED;
            }
            LOG.info("Version or ingestion schema changed for {} in {}: {} -> {}.", itemKey, spaceKey, stored.version(),
                    attachment.version());
        }
        var name = requireNonNullElse(attachment.title(), "");
        long listedSize = requireNonNullElse(attachment.fileSize(), 0L);
        return switch (admission.admit(name, listedSize, limit -> client.downloadAttachment(downloadLinkOf(attachment), limit))) {
            case Admitted(var content) -> syncContent(itemKey, attachment, page, content, stored);
            case UnsupportedType(var reason, var isError) -> skipped(itemKey, reason, isError);
            case TooLarge tooLarge -> skipped(itemKey, "it %s".formatted(tooLarge.description()), false);
        };
    }

    private static String downloadLinkOf(ConfluenceAttachment attachment) {
        if (isNullOrEmpty(attachment.downloadLink())) {
            throw new IllegalStateException("Attachment %s has no download link.".formatted(attachment.id()));
        }
        return attachment.downloadLink();
    }

    private ItemOutcome syncContent(String itemKey, ConfluenceAttachment attachment, ConfluencePage page, byte[] content,
                                    @Nullable ConfluenceFingerprint stored) {
        var name = requireNonNullElse(attachment.title(), "");
        var pageTitle = requireNonNullElse(page.title(), "");
        var contentHash = ContentHash.of(content, String.valueOf(INGESTION_SCHEMA_VERSION), pageTitle, name);
        if (stored != null && contentHash.equals(stored.contentHash())) {
            boolean metadataChanged = metadataChanged(stored, attachment, page);
            if (metadataChanged) {
                writes.setPayload(metadataFields(attachment, page), stored.storedPointIds());
            }
            writes.saveFingerprint(itemKey, ConfluenceFingerprint.ofAttachment(attachment, page, contentHash, stored.storedPointIds()));
            return ItemOutcome.processedIf(metadataChanged);
        }
        ExtractedDocument document;
        try {
            document = extractor.extract(name, content);
        } catch (ProtectedDocumentException e) {
            return skipped(itemKey, e.getMessage(), false);
        }
        var identity = Identity.confluence(spaceKey, page.id(), pageTitle, pageUrl(client, page), attachment.id(), name,
                attachment.mediaType());
        var parts = AttachmentParts.of(identity, document, characterBudget);
        var previousPointIds = stored == null ? List.<PointId>of() : stored.storedPointIds();
        var pointIds = parts.stream().map(Part::pointId).toList();
        writes.replaceParts(itemKey, parts, previousPointIds, ConfluenceFingerprint.ofAttachment(attachment, page, contentHash, pointIds));
        LOG.info("Ingested {} part(s) of {} in space {}.", parts.size(), itemKey, spaceKey);
        return PROCESSED;
    }

    private void updateMetadataOnly(String itemKey, ConfluenceAttachment attachment, ConfluencePage page, ConfluenceFingerprint stored) {
        writes.setPayload(metadataFields(attachment, page), stored.storedPointIds());
        var contentHash = requireNonNullElse(stored.contentHash(), "");
        writes.saveFingerprint(itemKey, ConfluenceFingerprint.ofAttachment(attachment, page, contentHash, stored.storedPointIds()));
        LOG.info("Updated metadata of {} in {} without re-embedding.", itemKey, writes.scope());
    }

    private ItemOutcome skipped(String itemKey, String reason, boolean isError) {
        if (isError) {
            LOG.error("Skipping Confluence item {} in {}: {}", itemKey, spaceKey, reason);
        } else {
            LOG.warn("Skipping Confluence item {} in {}: {}", itemKey, spaceKey, reason);
        }
        return SKIPPED;
    }

    private Map<String, Object> metadataFields(ConfluenceAttachment attachment, ConfluencePage page) {
        var fields = new HashMap<String, Object>();
        fields.put(PAGE_ID, page.id());
        fields.put(PAGE_URL, pageUrl(client, page));
        fields.put(MEDIA_TYPE, attachment.mediaType());
        return fields;
    }

    private static boolean isUnchanged(ConfluenceFingerprint stored, ConfluenceAttachment attachment, ConfluencePage page) {
        return Objects.equals(stored.version(), attachment.version()) && stored.hasCurrentSchema()
                && Objects.equals(stored.title(), page.title()) && Objects.equals(stored.attachmentName(), attachment.title());
    }

    private static boolean metadataChanged(ConfluenceFingerprint stored, ConfluenceAttachment attachment, ConfluencePage page) {
        return !Objects.equals(stored.pageId(), page.id()) || !Objects.equals(stored.webui(), page.webUiLink())
                || !Objects.equals(stored.mediaType(), attachment.mediaType());
    }
}
