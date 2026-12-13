// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.graph.GraphClient;
import org.quaia.core.clients.graph.GraphClient.DeltaPage;
import org.quaia.core.clients.graph.GraphClient.DeltaResyncRequiredException;
import org.quaia.core.clients.graph.GraphClient.DriveItem;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.sync.FingerprintStore;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncStateStore;
import org.quaia.core.utils.NamePatterns;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.sync.ItemOutcome.ItemIsolation;
import org.quaia.rag.sync.ItemOutcome.ItemTally;
import org.quaia.rag.sync.SharePointSync.FolderTree.Folder;
import org.quaia.rag.sync.SourceSync.SyncResult;
import org.quaia.rag.sync.sharepoint.SharePointFiles;
import org.quaia.rag.sync.sharepoint.SharePointFiles.FileFingerprint;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.google.common.base.Strings.isNullOrEmpty;
import static java.util.Collections.unmodifiableMap;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.rag.sync.ItemOutcome.ItemIsolation.isolated;

/**
 * Syncs one SharePoint drive, or one folder of it, by delta enumeration: a drive-wide run resumes from the stored delta link, a
 * folder-scoped run enumerates the whole drive and keeps only the folder's files, and a complete full enumeration reconciles deletions.
 */
@Singleton
public final class SharePointSync implements SourceSync<SharePointSyncRequest> {
    private static final Logger LOG = LoggerFactory.getLogger(SharePointSync.class);

    private final RagSyncConfig config;
    private final Provider<VectorIndex> vectorIndex;
    private final Provider<MetadataRecords> metadataRecords;
    private final DocumentExtractor extractor;
    private final Provider<GraphClient> graphClients;

    @Inject
    SharePointSync(@NotNull RagSyncConfig config, @NotNull Provider<VectorIndex> vectorIndex,
                   @NotNull Provider<MetadataRecords> metadataRecords, @NotNull DocumentExtractor extractor,
                   @NotNull Provider<GraphClient> graphClients) {
        this.config = config;
        this.vectorIndex = vectorIndex;
        this.metadataRecords = metadataRecords;
        this.extractor = extractor;
        this.graphClients = graphClients;
    }

    /** The state of a drive: the delta link its next drive-wide run resumes from, and its folder tree. */
    record DriveState(@Nullable String deltaLink, @Nullable Map<String, Folder> folders) {
        FolderTree tree() {
            return new FolderTree(requireNonNullElse(folders, Map.of()));
        }
    }

    @Override
    public @NotNull SyncSource source() {
        return SyncSource.SHAREPOINT;
    }

    @Override
    public @NotNull SyncResult sync(@NotNull SharePointSyncRequest request, @NotNull HeldLock lock) {
        var graph = graphClients.get();
        var records = metadataRecords.get();
        var index = vectorIndex.get();
        var fingerprints = new FingerprintStore(records);
        var writes = new DocumentWrites(lock, index, config.qdrant().sharepointCollectionName(), fingerprints);
        var files = new SharePointFiles(config, extractor, graph, writes);
        return new Run(request, lock, graph, fingerprints, writes, new SyncStateStore(records), files).execute();
    }

    /** A delta enumeration: its items besides the live folders, those folders, its final delta link and whether it began at the root. */
    private record Enumeration(List<DriveItem> items, Map<String, Folder> folders, @Nullable String deltaLink, boolean isFull) {
    }

    private static boolean isFile(DriveItem item) {
        return item.hasFile() && !item.hasDeleted();
    }

    private final class Run {
        private final String driveId;
        private final @Nullable String folderPath;
        private final @Nullable String namePattern;
        private final HeldLock lock;
        private final GraphClient graph;
        private final FingerprintStore fingerprints;
        private final DocumentWrites writes;
        private final SyncStateStore states;
        private final SharePointFiles files;
        private final Map<String, FileFingerprint> stored = new LinkedHashMap<>();
        private int deleted;

        private Run(SharePointSyncRequest request, HeldLock lock, GraphClient graph, FingerprintStore fingerprints, DocumentWrites writes,
                    SyncStateStore states, SharePointFiles files) {
            this.driveId = request.driveId();
            this.folderPath = request.folderPath();
            this.namePattern = request.attachmentNamePattern();
            this.lock = lock;
            this.graph = graph;
            this.fingerprints = fingerprints;
            this.writes = writes;
            this.states = states;
            this.files = files;
        }

        SyncResult execute() {
            boolean isFolderScoped = !isNullOrEmpty(folderPath);
            LOG.info("Starting SharePoint sync for drive {} (folder: {}).", driveId, isFolderScoped ? folderPath : "root");
            stored.putAll(fingerprints.loadScope(lock.scope(), FileFingerprint.class));
            var state = states.cursor(lock.scope(), DriveState.class).orElse(new DriveState(null, null));
            var enumeration = enumerate(isFolderScoped ? null : state.deltaLink());
            var deletedIds = enumeration.items().stream().filter(DriveItem::hasDeleted).map(DriveItem::id).toList();
            var tree = state.tree().merged(enumeration.folders(), deletedIds);
            // Taken before any filter: reconciliation must never delete a file that only a filter hid.
            var listedIds = enumeration.items().stream().filter(SharePointSync::isFile).map(DriveItem::id).collect(Collectors.toSet());
            var items = filtered(enumeration.items(), tree, isFolderScoped);
            repairStoredLocations(tree);
            var tally = syncItems(items, tree);
            reconcile(enumeration, listedIds, isFolderScoped);
            boolean isAdvancing = !isNullOrEmpty(enumeration.deltaLink()) && !isFolderScoped && tally.failed() == 0;
            states.save(lock.scope(), new DriveState(isAdvancing ? enumeration.deltaLink() : state.deltaLink(), tree.folders()));
            var status = tally.failed() > 0 ? SyncStatus.COMPLETED_WITH_ERRORS : SyncStatus.COMPLETED;
            LOG.info("SharePoint sync for drive {} finished ({}): {} processed, {} skipped, {} failed, {} deleted.", driveId, status,
                    tally.processed(), tally.skipped(), tally.failed(), deleted);
            return new SyncResult(status, tally.processed());
        }

        private Enumeration enumerate(@Nullable String storedDeltaLink) {
            var items = new ArrayList<DriveItem>();
            var folders = new LinkedHashMap<String, Folder>();
            var link = storedDeltaLink;
            boolean isFull = link == null;
            boolean hasRestarted = false;
            while (true) {
                DeltaPage page;
                try {
                    page = graph.deltaPage(driveId, link);
                } catch (DeltaResyncRequiredException resync) {
                    if (link == null || hasRestarted) {
                        throw resync;
                    }
                    LOG.warn("Stored SharePoint delta link unusable ({}); restarting a full enumeration.", resync.getMessage());
                    items.clear();
                    folders.clear();
                    link = null;
                    isFull = true;
                    hasRestarted = true;
                    continue;
                }
                for (var item : page.items()) {
                    if (item.hasFolder() && !item.hasDeleted()) {
                        folders.put(item.id(), new Folder(item.name(), item.hasRoot() ? null : item.parentId()));
                    } else {
                        items.add(item);
                    }
                }
                if (isNullOrEmpty(page.nextLink())) {
                    return new Enumeration(items, folders, page.deltaLink(), isFull);
                }
                link = page.nextLink();
            }
        }

        private List<DriveItem> filtered(List<DriveItem> items, FolderTree tree, boolean isFolderScoped) {
            var kept = items;
            if (isFolderScoped) {
                var scopeFolderId = tree.resolve(folderPath).orElseThrow(() -> new NoSuchElementException(
                        "Folder '%s' not found in drive %s; the path is relative to the drive root.".formatted(folderPath, driveId)));
                kept = kept.stream().filter(item -> isFile(item) && tree.ancestorIds(item.parentId()).contains(scopeFolderId)).toList();
            }
            if (!isNullOrEmpty(namePattern)) {
                var pattern = NamePatterns.compile(namePattern);
                kept = kept.stream().filter(item -> item.hasDeleted() || pattern.matcher(item.name()).find()).toList();
            }
            return kept;
        }

        // A renamed or moved folder's descendants are not reported again by a delta, so their stored location is compared with the tree.
        private void repairStoredLocations(FolderTree tree) {
            for (var entry : List.copyOf(stored.entrySet())) {
                var fingerprint = entry.getValue();
                var item = fingerprint.asDriveItem();
                boolean isLocationStale = !tree.folderPath(item.parentId()).equals(fingerprint.folderPath())
                        || !tree.ancestorIds(item.parentId()).equals(fingerprint.ancestorIds());
                if (tree.contains(item.parentId()) && isLocationStale) {
                    stored.put(entry.getKey(), files.updatePayload(item, tree, fingerprint));
                }
            }
        }

        private ItemTally syncItems(List<DriveItem> items, FolderTree tree) {
            var outcomes = new ArrayList<ItemOutcome>(items.size());
            for (var item : items) {
                if (item.hasDeleted()) {
                    deleted += deleteItemTree(item.id());
                } else if (isFile(item)) {
                    lock.verifyHolder();
                    outcomes.add(syncFile(item, tree));
                }
            }
            return ItemTally.of(outcomes);
        }

        private ItemOutcome syncFile(DriveItem item, FolderTree tree) {
            return isolated("SharePoint item %s".formatted(item.id()), () -> files.sync(driveId, item, tree, stored),
                    failure -> LOG.error("Failed to sync SharePoint item {} in drive {}: {}", item.id(), driveId, errorMessageOf(failure),
                            failure));
        }

        private void reconcile(Enumeration enumeration, Set<String> listedIds, boolean isFolderScoped) {
            if (enumeration.isFull() && !isFolderScoped && !isNullOrEmpty(enumeration.deltaLink())) {
                for (var entry : List.copyOf(stored.entrySet())) {
                    if (!listedIds.contains(entry.getValue().itemId())) {
                        deletePoints(entry.getKey(), entry.getValue());
                        deleted++;
                    }
                }
            } else if (isFolderScoped) {
                LOG.debug("Folder-scoped run: deletions are left to the next drive-wide run.");
            } else if (!enumeration.isFull()) {
                LOG.debug("Incremental delta run: deletions need a full enumeration.");
            } else {
                LOG.warn("Delta enumeration did not complete; skipping deletions for this run.");
            }
        }

        /** Deletes the stored file with the deleted item's id and every stored file below it, when the item is a folder. */
        private int deleteItemTree(String itemId) {
            int deletedFiles = 0;
            for (var entry : List.copyOf(stored.entrySet())) {
                var fingerprint = entry.getValue();
                if (itemId.equals(fingerprint.itemId()) || fingerprint.ancestorIds().contains(itemId)) {
                    deletePoints(entry.getKey(), fingerprint);
                    stored.remove(entry.getKey());
                    deletedFiles++;
                }
            }
            return deletedFiles;
        }

        private void deletePoints(String itemKey, FileFingerprint fingerprint) {
            writes.remove(itemKey, fingerprint.pointIds(), List.of());
            LOG.info("Deleted removed SharePoint item {} ({} point(s)).", itemKey, fingerprint.pointIds().size());
        }
    }

    /**
     * The folders of a drive by id, each with its name and parent, from which a file's ancestor folders and its folder path are derived;
     * the drive root, the one folder without a parent, contributes no path segment.
     */
    public record FolderTree(@NotNull Map<String, Folder> folders) {
        private static final String SEPARATOR = "/";

        public FolderTree {
            folders = unmodifiableMap(new LinkedHashMap<>(folders));
        }

        /** A folder as the tree stores it; a folder without a parent is the drive root. */
        public record Folder(@NotNull String name, @Nullable String parent) {
            public Folder {
                name = requireNonNullElse(name, "");
            }

            private String pathSegment() {
                return parent == null || parent.isEmpty() ? "" : name;
            }
        }

        /** The tree with the updated folders added or replaced, in the order of first insertion, and the removed ones left out. */
        public @NotNull FolderTree merged(@NotNull Map<String, Folder> updates, @NotNull Collection<String> removedIds) {
            var merged = new LinkedHashMap<>(folders);
            merged.putAll(updates);
            merged.keySet().removeAll(removedIds);
            return new FolderTree(merged);
        }

        public boolean contains(@Nullable String folderId) {
            return folderId != null && folders.containsKey(folderId);
        }

        /**
         * The ids of the folders above an item, nearest first, starting with its parent; the walk stops at the root, at a parent the tree
         * does not know, or where a cycle left by a move would repeat a folder.
         */
        public @NotNull List<String> ancestorIds(@Nullable String parentId) {
            var ancestors = new LinkedHashSet<String>();
            var parent = parentId;
            while (parent != null && !parent.isEmpty() && ancestors.add(parent)) {
                var folder = folders.get(parent);
                parent = folder == null ? null : folder.parent();
            }
            return List.copyOf(ancestors);
        }

        /** The slash-joined names of the folders above an item, relative to the drive root; empty for an item in the root. */
        public @NotNull String folderPath(@Nullable String parentId) {
            return String.join(SEPARATOR, pathSegments(parentId));
        }

        /** The id of the first folder whose path from the drive root has the non-empty segments of the given path. */
        public @NotNull Optional<String> resolve(@NotNull String folderPath) {
            var wanted = nonEmpty(List.of(folderPath.split(SEPARATOR, -1)));
            return folders.keySet().stream().filter(folderId -> pathSegments(folderId).equals(wanted)).findFirst();
        }

        private List<String> pathSegments(@Nullable String parentId) {
            var segments = new ArrayList<String>();
            for (var folderId : ancestorIds(parentId).reversed()) {
                var folder = folders.get(folderId);
                segments.add(folder == null ? "" : folder.pathSegment());
            }
            return nonEmpty(segments);
        }

        private static List<String> nonEmpty(List<String> segments) {
            return segments.stream().filter(segment -> !segment.isEmpty()).toList();
        }
    }
}
