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
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.confluence.ConfluenceClient;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluenceAttachment;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluencePage;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.sync.FingerprintStore;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncStateStore;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.utils.NamePatterns;
import org.quaia.core.utils.TaskContext;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.sync.ConfluenceSync.ConfluenceListing.Attachment;
import org.quaia.rag.sync.ConfluenceSync.ConfluenceListing.ConfluenceItem;
import org.quaia.rag.sync.ConfluenceSync.ConfluenceListing.PageBody;
import org.quaia.rag.sync.ItemOutcome.ItemIsolation;
import org.quaia.rag.sync.ItemOutcome.ItemTally;
import org.quaia.rag.sync.JiraSync.SyncCursor;
import org.quaia.rag.sync.SourceSync.SyncResult;
import org.quaia.rag.sync.confluence.ConfluenceAttachments;
import org.quaia.rag.sync.confluence.ConfluencePages;
import org.quaia.rag.sync.confluence.ConfluencePages.ConfluenceFingerprint;

import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

import static com.google.common.base.Strings.isNullOrEmpty;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;
import static org.quaia.rag.sync.ConfluenceSync.ConfluenceListing.isAttachmentKey;
import static org.quaia.rag.sync.ConfluenceSync.ConfluenceListing.pageKey;
import static org.quaia.rag.sync.ItemOutcome.ItemIsolation.isolated;
import static java.util.Objects.requireNonNullElse;

/**
 * Syncs a Confluence space, or one page of it, into the documents collection: the page bodies and attachments that are new or changed are
 * stored, the metadata of moved or renamed ones kept current, and the items gone from the space removed once a listing is complete.
 */
@Singleton
public final class ConfluenceSync implements SourceSync<ConfluenceSyncRequest> {
    private static final Logger LOG = LoggerFactory.getLogger(ConfluenceSync.class);
    static final int ATTACHMENT_LISTING_CONCURRENCY = 4;
    private static final String SPACE_KEY = "spaceKey";

    private final RagSyncConfig config;
    private final Provider<VectorIndex> vectorIndex;
    private final Provider<MetadataRecords> metadataRecords;
    private final DocumentExtractor extractor;
    private final BudgetManager budgetManager;
    private final InstantSource clock;
    private final Provider<ConfluenceClient> clients;

    @Inject
    ConfluenceSync(@NotNull RagSyncConfig config, @NotNull Provider<VectorIndex> vectorIndex,
                   @NotNull Provider<MetadataRecords> metadataRecords, @NotNull DocumentExtractor extractor,
                   @NotNull BudgetManager budgetManager, @NotNull Provider<ConfluenceClient> clients) {
        this(config, vectorIndex, metadataRecords, extractor, budgetManager, InstantSource.system(), clients);
    }

    ConfluenceSync(@NotNull RagSyncConfig config, @NotNull Provider<VectorIndex> vectorIndex,
                   @NotNull Provider<MetadataRecords> metadataRecords, @NotNull DocumentExtractor extractor,
                   @NotNull BudgetManager budgetManager, @NotNull InstantSource clock, @NotNull Provider<ConfluenceClient> clients) {
        this.config = config;
        this.vectorIndex = vectorIndex;
        this.metadataRecords = metadataRecords;
        this.extractor = extractor;
        this.budgetManager = budgetManager;
        this.clock = clock;
        this.clients = clients;
    }

    @Override
    public @NotNull SyncSource source() {
        return SyncSource.CONFLUENCE;
    }

    /**
     * {@inheritDoc}
     *
     * @throws java.util.NoSuchElementException if Confluence has no space with the request's key
     * @throws IllegalStateException            if the Confluence settings are missing
     */
    @Override
    public @NotNull SyncResult sync(@NotNull ConfluenceSyncRequest request, @NotNull HeldLock lock) {
        return new Run(request, lock).execute();
    }

    private final class Run {
        private final ConfluenceSyncRequest request;
        private final String spaceKey;
        private final HeldLock lock;
        private final ConfluenceClient client = clients.get();
        private final String collection = config.qdrant().confluenceCollectionName();
        private final VectorIndex index = vectorIndex.get();
        private final MetadataRecords records = metadataRecords.get();
        private final FingerprintStore fingerprints = new FingerprintStore(records);
        private final DocumentWrites writes;
        private final ConfluencePages pages;
        private final ConfluenceAttachments attachments;

        private Run(ConfluenceSyncRequest request, HeldLock lock) {
            this.request = request;
            this.spaceKey = request.spaceKey();
            this.lock = lock;
            this.writes = new DocumentWrites(lock, index, collection, fingerprints);
            this.pages = new ConfluencePages(spaceKey, client, writes, config.getChunkCharacterBudget());
            this.attachments = new ConfluenceAttachments(spaceKey, client, writes, extractor, config);
        }

        SyncResult execute() {
            var runStart = clock.instant();
            var listing = list();
            if (!listing.complete()) {
                LOG.warn("Listing for scope {} was incomplete; nothing is deleted this run.", lock.scope());
            }
            var stored = storedFingerprints();
            var removed = listing.removedFrom(stored);
            for (var itemKey : removed.keySet()) {
                LOG.info("Item {} of scope {} no longer exists; scheduling removal.", itemKey, lock.scope());
            }
            lock.verifyHolder();
            for (var entry : removed.entrySet()) {
                delete(entry.getKey(), entry.getValue());
            }
            var tally = process(listing, stored);
            int processed = removed.size() + tally.processed();
            boolean clean = tally.failed() == 0 && listing.complete();
            var status = clean ? SyncStatus.COMPLETED : SyncStatus.COMPLETED_WITH_ERRORS;
            LOG.info("Confluence sync of {} finished ({}): {} processed, {} skipped, {} failed.", lock.scope(), status, processed,
                    tally.skipped(), tally.failed());
            if (clean) {
                lock.verifyHolder();
                new SyncStateStore(records).save(lock.scope(), SyncCursor.at(runStart, processed));
            }
            return new SyncResult(status, processed);
        }

        private ConfluenceListing list() {
            var spaceId = client.spaceId(spaceKey);
            var listedPages = listPages(spaceId);
            var pageList = listedPages.orElse(List.of());
            var attachmentsByPageId = new LinkedHashMap<String, List<ConfluenceAttachment>>();
            boolean complete = listedPages.isPresent();
            var listings = attachmentListings(pageList);
            for (int index = 0; index < pageList.size(); index++) {
                var pageAttachments = listings.get(index);
                if (pageAttachments.isPresent()) {
                    attachmentsByPageId.put(pageList.get(index).id(), pageAttachments.get());
                } else {
                    complete = false;
                }
            }
            var namePattern = isNullOrEmpty(request.attachmentNamePattern()) ? null : NamePatterns.compile(request.attachmentNamePattern());
            return ConfluenceListing.of(complete, pageList, attachmentsByPageId, namePattern);
        }

        // A page-scoped listing reads its one page with the body, which the page body's sync then reuses.
        private Optional<List<ConfluencePage>> listPages(String spaceId) {
            try {
                if (request.pageId() == null) {
                    return Optional.of(client.pagesInSpace(spaceId));
                }
                var page = client.page(String.valueOf(request.pageId()));
                if (page.isEmpty()) {
                    return Optional.of(List.of());
                }
                if (Objects.equals(page.get().spaceId(), spaceId)) {
                    return Optional.of(List.of(page.get()));
                }
                LOG.error("Listing pages for space {} failed; the run will delete nothing: page {} does not belong to space {}.", spaceKey,
                        request.pageId(), spaceKey);
                return Optional.empty();
            } catch (RuntimeException e) {
                rethrowIfCancelled("Listing the pages of space %s".formatted(spaceKey), e);
                LOG.error("Listing pages for space {} failed; the run will delete nothing.", spaceKey, e);
                return Optional.empty();
            }
        }

        private List<Optional<List<ConfluenceAttachment>>> attachmentListings(List<ConfluencePage> listedPages) {
            var permits = new Semaphore(ATTACHMENT_LISTING_CONCURRENCY);
            return TaskContext.capture(budgetManager).runForEachFailingFast(listedPages, page -> attachmentsOf(page, permits));
        }

        private Optional<List<ConfluenceAttachment>> attachmentsOf(ConfluencePage page, Semaphore permits) {
            try {
                permits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw cancellationOf("Listing the attachments of page %s was cancelled.".formatted(page.id()), e);
            }
            try {
                return Optional.of(client.pageAttachments(page.id()));
            } catch (RuntimeException e) {
                rethrowIfCancelled("Listing the attachments of page %s".formatted(page.id()), e);
                LOG.error("Listing attachments of page {} failed; the run will delete nothing.", page.id(), e);
                return Optional.empty();
            } finally {
                permits.release();
            }
        }

        private Map<String, ConfluenceFingerprint> storedFingerprints() {
            var stored = fingerprints.loadScope(lock.scope(), ConfluenceFingerprint.class);
            if (hasLostItsPoints(stored)) {
                stored = resetFingerprints(stored);
            }
            if (request.pageId() == null) {
                return stored;
            }
            var pageId = String.valueOf(request.pageId());
            var ofPage = new LinkedHashMap<String, ConfluenceFingerprint>();
            for (var entry : stored.entrySet()) {
                var itemKey = entry.getKey();
                if (itemKey.equals(pageKey(pageId)) || (isAttachmentKey(itemKey) && pageId.equals(entry.getValue().pageId()))) {
                    ofPage.put(itemKey, entry.getValue());
                }
            }
            return Collections.unmodifiableMap(ofPage);
        }

        // The collection is shared by every space and recreated when its vectors change, so whether the points are gone is asked per
        // space; fingerprints without points (an empty page) cannot tell.
        private boolean hasLostItsPoints(Map<String, ConfluenceFingerprint> stored) {
            if (stored.values().stream().noneMatch(ConfluenceFingerprint::hasPoints)) {
                return false;
            }
            return !index.hasPoints(collection, new VectorFilter(List.of(spaceCondition()), List.of()));
        }

        private Map<String, ConfluenceFingerprint> resetFingerprints(Map<String, ConfluenceFingerprint> stored) {
            LOG.info("Stored points of {} are missing; resetting its {} fingerprint(s).", lock.scope(), stored.size());
            lock.verifyHolder();
            for (var itemKey : stored.keySet()) {
                fingerprints.delete(lock.scope(), itemKey);
            }
            return Map.of();
        }

        // The point ids hold no space, so a copy of the item that another space's sync stored under the same ids stays.
        private void delete(String itemKey, ConfluenceFingerprint fingerprint) {
            var pointIds = fingerprint.storedPointIds();
            writes.remove(itemKey, pointIds, List.of(spaceCondition()));
            LOG.info("Deleted removed item {} of scope {} ({} point(s)).", itemKey, lock.scope(), pointIds.size());
        }

        private ItemTally process(ConfluenceListing listing, Map<String, ConfluenceFingerprint> stored) {
            var outcomes = new ArrayList<ItemOutcome>(listing.expected().size());
            for (var item : listing.expected().values()) {
                outcomes.add(process(item, stored.get(item.key())));
            }
            return ItemTally.of(outcomes);
        }

        private ItemOutcome process(ConfluenceItem item, @Nullable ConfluenceFingerprint stored) {
            return isolated("Confluence item %s".formatted(item.key()), () -> {
                lock.verifyHolder();
                return switch (item) {
                    case Attachment(var attachment, var page) -> attachments.sync(attachment, page, stored);
                    case PageBody(var page) -> request.skipPageBody() ? ItemOutcome.UNCHANGED : pages.sync(page, stored);
                };
            }, failure -> LOG.error("Failed to sync Confluence item {} in {}: {}", item.key(), spaceKey, errorMessageOf(failure), failure));
        }

        private FieldCondition spaceCondition() {
            return new FieldCondition(SPACE_KEY, new MatchValue(spaceKey));
        }
    }

    /**
     * What one listing of a scope found: the items the run syncs, in the order of the listing, and the keys of every item that exists,
     * which a name pattern does not narrow.
     *
     * @param complete whether every listing call succeeded, without which nothing may be removed
     */
    public record ConfluenceListing(boolean complete, @NotNull SequencedMap<String, ConfluenceItem> expected,
                                    @NotNull Set<String> existingItemKeys) {
        private static final String PAGE_KEY_PREFIX = "page:";
        private static final String ATTACHMENT_KEY_PREFIX = "attachment:";

        public ConfluenceListing {
            expected = Collections.unmodifiableSequencedMap(new LinkedHashMap<>(expected));
            existingItemKeys = Set.copyOf(existingItemKeys);
        }

        /** An item of a space that the run syncs. */
        public sealed interface ConfluenceItem permits PageBody, Attachment {
            /** The key the item's fingerprint is stored under, {@code page:<id>} or {@code attachment:<id>}. */
            @NotNull String key();
        }

        public record PageBody(@NotNull ConfluencePage page) implements ConfluenceItem {
            @Override
            public @NotNull String key() {
                return pageKey(page.id());
            }
        }

        public record Attachment(@NotNull ConfluenceAttachment attachment, @NotNull ConfluencePage page) implements ConfluenceItem {
            @Override
            public @NotNull String key() {
                return "%s%s".formatted(ATTACHMENT_KEY_PREFIX, attachment.id());
            }
        }

        /**
         * Classifies a listing: every page body is expected, and so is every attachment whose title the name pattern finds; every listed
         * attachment exists, whatever its title.
         *
         * @param attachmentsByPageId the attachments of each page whose listing succeeded
         */
        public static @NotNull ConfluenceListing of(boolean complete, @NotNull List<ConfluencePage> pages,
                                                    @NotNull Map<String, List<ConfluenceAttachment>> attachmentsByPageId,
                                                    @Nullable Pattern namePattern) {
            var expected = new LinkedHashMap<String, ConfluenceItem>();
            var pagesById = new LinkedHashMap<String, ConfluencePage>();
            for (var page : pages) {
                var item = new PageBody(page);
                expected.put(item.key(), item);
                pagesById.put(page.id(), page);
            }
            var existingItemKeys = new HashSet<>(expected.keySet());
            for (var pageAttachments : attachmentsByPageId.entrySet()) {
                for (var attachment : pageAttachments.getValue()) {
                    var item = new Attachment(attachment, pagesById.get(pageAttachments.getKey()));
                    existingItemKeys.add(item.key());
                    if (namePattern == null || namePattern.matcher(requireNonNullElse(attachment.title(), "")).find()) {
                        expected.put(item.key(), item);
                    }
                }
            }
            return new ConfluenceListing(complete, expected, existingItemKeys);
        }

        public static @NotNull String pageKey(@NotNull String pageId) {
            return "%s%s".formatted(PAGE_KEY_PREFIX, pageId);
        }

        public static boolean isAttachmentKey(@NotNull String itemKey) {
            return itemKey.startsWith(ATTACHMENT_KEY_PREFIX);
        }

        /** The stored items that no longer exist, in their stored order; none when the listing is incomplete, as they may still exist. */
        public <T> @NotNull SequencedMap<String, T> removedFrom(@NotNull Map<String, T> stored) {
            var removed = new LinkedHashMap<String, T>();
            if (complete) {
                for (var entry : stored.entrySet()) {
                    if (!existingItemKeys.contains(entry.getKey())) {
                        removed.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            return Collections.unmodifiableSequencedMap(removed);
        }
    }
}
