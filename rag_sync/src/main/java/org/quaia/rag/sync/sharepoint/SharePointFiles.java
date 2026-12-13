// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync.sharepoint;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.graph.GraphClient;
import org.quaia.core.clients.graph.GraphClient.DriveItem;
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
import org.quaia.rag.sync.DocumentWrites;
import org.quaia.rag.sync.ItemAdmission;
import org.quaia.rag.sync.ItemAdmission.Admitted;
import org.quaia.rag.sync.ItemAdmission.TooLarge;
import org.quaia.rag.sync.ItemAdmission.UnsupportedType;
import org.quaia.rag.sync.ItemOutcome;
import org.quaia.rag.sync.SharePointSync.FolderTree;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.clients.vector.sync.ContentHash.INGESTION_SCHEMA_VERSION;
import static org.quaia.rag.sync.ItemOutcome.PROCESSED;
import static org.quaia.rag.sync.ItemOutcome.SKIPPED;
import static org.quaia.rag.sync.ItemOutcome.UNCHANGED;

/** Decides for each listed file of one SharePoint run whether it is skipped, updated in its payload only or ingested, and does it. */
public final class SharePointFiles {
    private static final Logger LOG = LoggerFactory.getLogger(SharePointFiles.class);
    private static final String SCHEMA_VERSION = String.valueOf(INGESTION_SCHEMA_VERSION);

    private final DocumentExtractor extractor;
    private final ItemAdmission admission;
    private final GraphClient graph;
    private final DocumentWrites writes;
    private final int characterBudget;

    /** Creates the file handling of one run, writing through the run's writes. */
    public SharePointFiles(@NotNull RagSyncConfig config, @NotNull DocumentExtractor extractor, @NotNull GraphClient graph,
                           @NotNull DocumentWrites writes) {
        this.extractor = extractor;
        this.admission = new ItemAdmission(extractor, config.getMaxAttachmentBytes());
        this.graph = graph;
        this.writes = writes;
        this.characterBudget = config.getChunkCharacterBudget();
    }

    /**
     * Syncs one listed file: an unchanged {@code cTag} leaves it unchanged, with only its payload updated when it was renamed or moved;
     * otherwise it is downloaded unless its type or size rules it out, and identical content keeps its points while new content is
     * extracted and indexed.
     *
     * @param stored the run's fingerprints by item key, in which a payload-only update of an unchanged file replaces the file's entry
     * @throws LockLostException if another request took the lock over before a write
     */
    public @NotNull ItemOutcome sync(@NotNull String driveId, @NotNull DriveItem item, @NotNull FolderTree tree,
                                     @NotNull Map<String, FileFingerprint> stored) {
        var itemKey = FileFingerprint.itemKey(item.id());
        var storedFingerprint = stored.get(itemKey);
        var folderPath = tree.folderPath(item.parentId());
        boolean isRenamedOrMoved = storedFingerprint != null
                && (!Objects.equals(storedFingerprint.name(), item.name()) || !Objects.equals(storedFingerprint.folderPath(), folderPath));
        if (storedFingerprint != null && Objects.equals(storedFingerprint.cTag(), item.cTag())) {
            if (isRenamedOrMoved) {
                stored.put(itemKey, updatePayload(item, tree, storedFingerprint));
            } else {
                LOG.debug("Skipping {}: cTag unchanged.", itemKey);
            }
            return UNCHANGED;
        }
        var subject = "%s (%s)".formatted(itemKey, item.name());
        return switch (admission.admit(item.name(), item.size(), limit -> graph.downloadItem(driveId, item.id(), limit))) {
            case Admitted(var content) -> syncContent(driveId, item, tree, content, storedFingerprint, isRenamedOrMoved);
            case UnsupportedType(var reason, var isError) -> skipped(driveId, item, "%s: %s".formatted(subject, reason), isError);
            case TooLarge tooLarge -> skipped(driveId, item, "%s %s".formatted(subject, tooLarge.description()), false);
        };
    }

    /**
     * Refreshes the name and location fields of a renamed or moved file's points without embedding anything, and stores its fingerprint
     * with the new name, folder path, ancestors and {@code eTag}.
     *
     * @return the stored fingerprint
     * @throws LockLostException if another request took the lock over before a write
     */
    public @NotNull FileFingerprint updatePayload(@NotNull DriveItem item, @NotNull FolderTree tree, @NotNull FileFingerprint stored) {
        var folderPath = tree.folderPath(item.parentId());
        writes.setPayload(Map.of("pageTitle", item.name(), "attachmentName", item.name(), "documentName", item.name(),
                "folderPath", folderPath, "folderAncestors", Identity.folderAncestors(folderPath),
                "breadcrumb", Identity.filePath(folderPath, item.name())), stored.pointIds());
        var fingerprint = stored.relocated(item.name(), folderPath, tree.ancestorIds(item.parentId()), item.eTag());
        writes.saveFingerprint(FileFingerprint.itemKey(item.id()), fingerprint);
        LOG.info("Payload-only update of {} ({} point(s)).", item.name(), stored.pointIds().size());
        return fingerprint;
    }

    private ItemOutcome syncContent(String driveId, DriveItem item, FolderTree tree, byte[] content,
                                    @Nullable FileFingerprint storedFingerprint, boolean isRenamedOrMoved) {
        var itemKey = FileFingerprint.itemKey(item.id());
        var contentHash = ContentHash.of(content, SCHEMA_VERSION);
        if (storedFingerprint != null && contentHash.equals(storedFingerprint.contentHash())) {
            if (isRenamedOrMoved) {
                updatePayload(item, tree, storedFingerprint);
            }
            writes.saveFingerprint(itemKey, fingerprintOf(item, tree, contentHash, storedFingerprint.pointIds()));
            return PROCESSED;
        }
        ExtractedDocument document;
        try {
            document = extractor.extract(item.name(), content);
        } catch (ProtectedDocumentException e) {
            return skipped(driveId, item, "%s (%s): %s".formatted(itemKey, item.name(), e.getMessage()), false);
        }
        var folderPath = tree.folderPath(item.parentId());
        var identity = Identity.sharePoint(item.id(), item.name(), requireNonNullElse(item.parentDriveId(), ""), folderPath,
                item.mimeType());
        var parts = AttachmentParts.of(identity, document, characterBudget);
        var pointIds = parts.stream().map(Part::pointId).toList();
        var previousPointIds = storedFingerprint == null ? List.<PointId>of() : storedFingerprint.pointIds();
        writes.replaceParts(itemKey, parts, previousPointIds, fingerprintOf(item, tree, contentHash, pointIds));
        LOG.info("Ingested {} part(s) of {} ({}).", parts.size(), itemKey, item.name());
        return PROCESSED;
    }

    private static ItemOutcome skipped(String driveId, DriveItem item, String reason, boolean isError) {
        if (isError) {
            LOG.error("Skipping SharePoint item {} in drive {}: {}", item.id(), driveId, reason);
        } else {
            LOG.warn("Skipping SharePoint item {} in drive {}: {}", item.id(), driveId, reason);
        }
        return SKIPPED;
    }

    private static FileFingerprint fingerprintOf(DriveItem item, FolderTree tree, String contentHash, List<PointId> pointIds) {
        return new FileFingerprint(item.id(), item.name(), item.cTag(), item.eTag(), tree.folderPath(item.parentId()),
                tree.ancestorIds(item.parentId()), contentHash, INGESTION_SCHEMA_VERSION, pointIds);
    }

    /**
     * The stored state of one synced SharePoint file: its tags, location, content hash and the points of its parts.
     *
     * @param cTag         the tag of the content the points were built from
     * @param eTag         the tag of the content and metadata last seen
     * @param folderPath   the folder path the points carry; none in a fingerprint stored without it
     * @param ancestorIds  the ids of the folders above the file, nearest first
     * @param pointIds     the ids of the file's points in the collection
     */
    public record FileFingerprint(@NotNull String itemId, @Nullable String name, @JsonProperty("ctag") @Nullable String cTag,
                                  @JsonProperty("etag") @Nullable String eTag, @Nullable String folderPath,
                                  @NotNull List<String> ancestorIds, @Nullable String contentHash, @Nullable Integer schemaVersion,
                                  @NotNull List<PointId> pointIds) {

        public FileFingerprint {
            if (itemId == null) {
                throw new IllegalArgumentException("A stored SharePoint fingerprint has no itemId");
            }
            ancestorIds = List.copyOf(requireNonNullElse(ancestorIds, List.of()));
            pointIds = List.copyOf(requireNonNullElse(pointIds, List.of()));
        }

        /** The key of a file's fingerprint in its scope, {@code file:<item id>}. */
        public static @NotNull String itemKey(@NotNull String itemId) {
            return "file:%s".formatted(itemId);
        }

        /** The fingerprint with the location and metadata of a payload-only update, its content fields kept. */
        @NotNull FileFingerprint relocated(@NotNull String newName, @NotNull String newFolderPath, @NotNull List<String> newAncestorIds,
                                           @Nullable String newETag) {
            return new FileFingerprint(itemId, newName, cTag, newETag, newFolderPath, newAncestorIds, contentHash, schemaVersion, pointIds);
        }

        /** The stored file as the drive item that a payload-only update reads, its parent being its nearest stored ancestor. */
        public @NotNull DriveItem asDriveItem() {
            var parentId = ancestorIds.isEmpty() ? null : ancestorIds.getFirst();
            return new DriveItem(itemId, requireNonNullElse(name, ""), 0, null, eTag, null, true, false, false, false, parentId, null);
        }
    }
}
