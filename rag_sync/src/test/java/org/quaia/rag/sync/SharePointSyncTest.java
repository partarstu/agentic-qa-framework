// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.graph.GraphClient;
import org.quaia.core.clients.graph.GraphClient.DeltaPage;
import org.quaia.core.clients.graph.GraphClient.DeltaResyncRequiredException;
import org.quaia.core.clients.graph.GraphClient.DriveItem;
import org.quaia.core.clients.vector.DocumentPage.ContentKind;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;
import org.quaia.core.clients.vector.sync.ContentHash;
import org.quaia.core.clients.vector.sync.FingerprintStore;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.core.clients.vector.sync.SyncStateStore;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.extraction.DocumentExtractor.ProtectedDocumentException;
import org.quaia.rag.extraction.DocumentExtractor.SkipReason;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;
import org.quaia.rag.sync.SharePointSync.DriveState;
import org.quaia.rag.sync.SharePointSync.FolderTree;
import org.quaia.rag.sync.SharePointSync.FolderTree.Folder;
import org.quaia.rag.sync.SourceSync.SyncResult;
import org.quaia.rag.sync.sharepoint.SharePointFiles;
import org.quaia.rag.sync.sharepoint.SharePointFiles.FileFingerprint;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedLinesOf;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.clients.vector.sync.ContentHash.INGESTION_SCHEMA_VERSION;

class SharePointSyncTest {
    private static final String DRIVE = "drive-1";
    private static final SyncScope SCOPE = new SyncScope("sharepoint", DRIVE);
    private static final String COLLECTION = "sharepoint_documents";
    private static final String STORED_DELTA = "https://graph/stored-delta";
    private static final String NEW_DELTA = "https://graph/new-delta";
    private static final byte[] CONTENT = "content".getBytes(UTF_8);
    private static final byte[] PNG = {1, 2, 3};
    private static final String CONTENT_HASH = ContentHash.of(CONTENT, String.valueOf(INGESTION_SCHEMA_VERSION));

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final TestLocks locks = new TestLocks(metadata.mock, SCOPE);
    private final FingerprintStore fingerprints = new FingerprintStore(metadata.mock);
    private final SyncStateStore states = new SyncStateStore(metadata.mock);
    private final VectorIndex index = mock(VectorIndex.class);
    private final GraphClient graph = mock(GraphClient.class);
    private final DocumentExtractor extractor = mock(DocumentExtractor.class);
    private Map<String, String> environment = Map.of();
    private final HeldLock lock = locks.lock();

    @BeforeEach
    void setUp() {
        when(extractor.skipReason(anyString())).thenReturn(Optional.empty());
        when(extractor.extract(anyString(), any())).thenReturn(new ExtractedDocument(List.of(new PageContent("extracted text", PNG)), 1));
        when(graph.downloadItem(eq(DRIVE), anyString(), anyInt())).thenReturn(CONTENT);
        delta(null, page(List.of(), null, NEW_DELTA));
    }

    @Nested
    class DeltaPaging {
        @Test
        void sync_shouldResumeADriveRunFromTheStoredDeltaLink_andSaveTheNewOne_whenTheRunIsClean() {
            saveState(STORED_DELTA, Map.of());
            delta(STORED_DELTA, page(List.of(), null, NEW_DELTA));

            sync(null, null);

            verify(graph, never()).deltaPage(DRIVE, null);
            assertThat(state().deltaLink()).isEqualTo(NEW_DELTA);
        }

        @Test
        void sync_shouldFollowEveryNextLinkToTheDeltaLink_andTreeTheLiveFolders_withoutAParentForTheRoot() {
            delta(null, page(List.of(graphRoot(), folder("f-docs", "Docs", "root")), "https://graph/next", null));
            delta("https://graph/next", page(List.of(file("i-1", "spec.pdf", "f-docs")), "", NEW_DELTA));

            var result = sync(null, null);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            assertThat(state()).isEqualTo(new DriveState(NEW_DELTA, Map.of("root", new Folder("root", null),
                    "f-docs", new Folder("Docs", "root"))));
            assertThat(onlyIngestedPart().folderPath()).isEqualTo("Docs");
        }

        @Test
        void sync_shouldEnumerateAFolderRunFully_andKeepTheStoredDeltaLink() {
            saveState(STORED_DELTA, Map.of());
            delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root"), file("i-1", "spec.pdf", "f-docs")),
                    null, NEW_DELTA));

            sync("Docs", null);

            verify(graph, never()).deltaPage(DRIVE, STORED_DELTA);
            assertThat(state().deltaLink()).isEqualTo(STORED_DELTA);
        }

        @Test
        void sync_shouldNeverDelete_whenTheEnumerationEndedWithoutADeltaLink() {
            saveState(STORED_DELTA, Map.of());
            delta(STORED_DELTA, page(List.of(), "https://graph/next", null));
            delta("https://graph/next", page(List.of(), null, null));
            storeFingerprint(fingerprint("i-gone", "gone.pdf", "c", "", List.of(), "h", point("p1")));

            var messages = loggedMessagesOf(SharePointSync.class, () -> sync(null, null));

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints()).containsKey("file:i-gone");
            assertThat(messages).contains("Incremental delta run: deletions need a full enumeration.");
            assertThat(state().deltaLink()).isEqualTo(STORED_DELTA);
        }

        @Test
        void sync_shouldWarnAndDeleteNothing_whenAFullEnumerationEndedWithoutADeltaLink() {
            delta(null, page(List.of(), null, null));
            storeFingerprint(fingerprint("i-gone", "gone.pdf", "c", "", List.of(), "h", point("p1")));

            var messages = loggedMessagesOf(SharePointSync.class, () -> sync(null, null));

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(messages).contains("Delta enumeration did not complete; skipping deletions for this run.");
        }
    }

    @Nested
    class Resync {
        @Test
        void sync_shouldRestartAFullEnumeration_whenTheStoredDeltaLinkIsUnusable_andReconcileWithIt() {
            saveState(STORED_DELTA, Map.of());
            var expired = resyncRequired("expired");
            when(graph.deltaPage(DRIVE, STORED_DELTA)).thenThrow(expired);
            delta(null, page(List.of(file("i-1", "kept.pdf", "root")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-gone", "gone.pdf", "c", "", List.of(), "h", point("p-gone")));

            var messages = loggedMessagesOf(SharePointSync.class, () -> sync(null, null));

            assertThat(messages).contains("Stored SharePoint delta link unusable (expired); restarting a full enumeration.",
                    "Deleted removed SharePoint item file:i-gone (1 point(s)).");
            verify(index).deleteByIds(COLLECTION, List.of(point("p-gone")));
            assertThat(storedFingerprints()).containsOnlyKeys("file:i-1");
            assertThat(state().deltaLink()).isEqualTo(NEW_DELTA);
        }

        @Test
        void sync_shouldDropWhatTheUnusableLinkListed_beforeRestarting() {
            saveState(STORED_DELTA, Map.of());
            delta(STORED_DELTA, page(List.of(folder("f-old", "Old", "root"), file("i-old", "old.pdf", "f-old")), "https://graph/next",
                    null));
            var refused = resyncRequired("refused");
            when(graph.deltaPage(DRIVE, "https://graph/next")).thenThrow(refused);
            delta(null, page(List.of(file("i-1", "kept.pdf", "root")), null, NEW_DELTA));

            sync(null, null);

            verify(graph, never()).downloadItem(eq(DRIVE), eq("i-old"), anyInt());
            assertThat(state().folders()).doesNotContainKey("f-old");
        }

        @Test
        void sync_shouldFail_whenTheFirstRequestOfAFullEnumerationIsRefused() {
            var gone = resyncRequired("gone");
            when(graph.deltaPage(DRIVE, null)).thenThrow(gone);

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(DeltaResyncRequiredException.class).hasMessage("gone");
            assertThat(states.cursor(SCOPE, DriveState.class)).isEmpty();
        }

        @Test
        void sync_shouldFail_whenALinkIsRefusedAfterTheRunsOneRestart() {
            saveState(STORED_DELTA, Map.of());
            var expired = resyncRequired("expired");
            var refusedAgain = resyncRequired("refused again");
            when(graph.deltaPage(DRIVE, STORED_DELTA)).thenThrow(expired);
            delta(null, page(List.of(), "https://graph/next", null));
            when(graph.deltaPage(DRIVE, "https://graph/next")).thenThrow(refusedAgain);

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(DeltaResyncRequiredException.class).hasMessage("refused again");
            verify(graph).deltaPage(DRIVE, null);
        }
    }

    @Nested
    class FolderScoping {
        @Test
        void sync_shouldSyncOnlyTheFilesBelowTheFolder() {
            delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root"), folder("f-other", "Other", "root"),
                    file("i-in", "inside.pdf", "f-docs"), file("i-out", "outside.pdf", "f-other")), null, NEW_DELTA));

            var result = sync("Docs", null);

            assertThat(result.processedCount()).isEqualTo(1);
            assertThat(ingestedParts()).extracting(Part::attachmentId).containsExactly("i-in");
        }

        @Test
        void sync_shouldResolveTheFolderPathRelativeToARootNamedRoot() {
            delta(null, page(List.of(graphRoot(), folder("f-docs", "Docs", "root"), file("i-in", "inside.pdf", "f-docs"),
                    file("i-top", "top.pdf", "root")), null, NEW_DELTA));

            var result = sync("Docs", null);

            assertThat(result.processedCount()).isEqualTo(1);
            assertThat(ingestedParts()).extracting(Part::attachmentId).containsExactly("i-in");
        }

        @Test
        void sync_shouldFailWithTheReason_whenTheDriveHasNoSuchFolder() {
            delta(null, page(List.of(graphRoot(), folder("f-docs", "Docs", "root")), null, NEW_DELTA));

            assertThatThrownBy(() -> sync("root/Docs", null)).isInstanceOf(NoSuchElementException.class)
                    .hasMessage("Folder 'root/Docs' not found in drive drive-1; the path is relative to the drive root.");
            verify(index, never()).upsert(anyString(), anyList());
        }

        @Test
        void sync_shouldNeitherSyncNorDeleteADeletedFileReportedWithItsFileFacet_inAFolderScopedRun() {
            delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root"),
                    deletedWithFileFacet(file("i-1", "gone.pdf", "f-docs"))), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "gone.pdf", "c", "Docs", List.of("f-docs", "root"), "h", point("p1")));

            var result = sync("Docs", null);

            assertThat(result.processedCount()).isZero();
            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints()).containsKey("file:i-1");
        }

        @Test
        void sync_shouldDeleteNothing_inAFolderScopedRun() {
            delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-gone", "gone.pdf", "c", "", List.of(), "h", point("p1")));

            var messages = loggedMessagesOf(SharePointSync.class, () -> sync("Docs", null));

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(messages).contains("Folder-scoped run: deletions are left to the next drive-wide run.");
        }

        @Test
        void sync_shouldNameTheFolderPathInSingleQuotesAsRequested_whenItHoldsAQuote() {
            delta(null, page(List.of(graphRoot(), folder("f-docs", "Docs", "root")), null, NEW_DELTA));

            assertThatThrownBy(() -> sync("Bob's \"Docs\"\\2026", null)).isInstanceOf(NoSuchElementException.class)
                    .hasMessage("Folder 'Bob's \"Docs\"\\2026' not found in drive drive-1; the path is relative to the drive root.");
        }
    }

    @Nested
    class NamePattern {
        @Test
        void sync_shouldSyncOnlyTheMatchingFiles_neverDeleteTheOthers_andStillDeleteTheDeletedOnes() {
            delta(null, page(List.of(folder("root", "", null), file("i-spec", "Spec.pdf", "root"), file("i-notes", "notes.pdf", "root"),
                    deleted(file("i-removed", "removed.pdf", "root"))), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-notes", "notes.pdf", "c-i-notes", "", List.of("root"), "h", point("p-notes")));
            storeFingerprint(fingerprint("i-removed", "removed.pdf", "c", "", List.of("root"), "h", point("p-removed")));
            storeFingerprint(fingerprint("i-gone", "gone.pdf", "c", "", List.of("root"), "h", point("p-gone")));

            sync(null, "^spec");

            assertThat(ingestedParts()).extracting(Part::attachmentId).containsExactly("i-spec");
            verify(index).deleteByIds(COLLECTION, List.of(point("p-removed")));
            verify(index).deleteByIds(COLLECTION, List.of(point("p-gone")));
            verify(index, never()).deleteByIds(COLLECTION, List.of(point("p-notes")));
        }
    }

    @Nested
    class FileDecisions {
        @Test
        void sync_shouldSkipAFileWithAnUnchangedCTag_withoutDownloadingIt() {
            delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root"), file("i-1", "spec.pdf", "f-docs")),
                    null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c-i-1", "Docs", List.of("f-docs", "root"), "h"));

            var messages = loggedMessagesOf(SharePointFiles.class, () -> assertThat(sync(null, null).processedCount()).isZero());

            assertThat(messages).containsExactly("Skipping file:i-1: cTag unchanged.");
            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
            verify(index, never()).upsert(anyString(), anyList());
        }

        @Test
        void sync_shouldSkipAFile_whenNeitherItNorItsFingerprintHasACTag() {
            delta(null, page(List.of(file("i-1", "spec.pdf", "root", 100, null)), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", null, "", List.of("root"), "h"));

            sync(null, null);

            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
        }

        @Test
        void sync_shouldUpdateOnlyThePayload_ofARenamedFileWithAnUnchangedCTag() {
            delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root"), file("i-1", "renamed.pdf", "f-docs")),
                    null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "old.pdf", "c-i-1", "Docs", List.of("f-docs", "root"), "h", point("p1"), point("p2")));

            var messages = loggedMessagesOf(SharePointFiles.class, () -> assertThat(sync(null, null).processedCount()).isZero());

            verify(index, never()).upsert(anyString(), anyList());
            verify(index).setPayload(COLLECTION, Map.of("pageTitle", "renamed.pdf", "attachmentName", "renamed.pdf",
                    "documentName", "renamed.pdf", "folderPath", "Docs", "folderAncestors", List.of("Docs"),
                    "breadcrumb", "Docs/renamed.pdf"), List.of(point("p1"), point("p2")));
            assertThat(storedFingerprints().get("file:i-1")).isEqualTo(new FileFingerprint("i-1", "renamed.pdf", "c-i-1", "e-i-1", "Docs",
                    List.of("f-docs", "root"), "h", 1, List.of(point("p1"), point("p2"))));
            assertThat(messages).containsExactly("Payload-only update of renamed.pdf (2 point(s)).");
        }

        @Test
        void sync_shouldUpdateThePayloadLocation_ofAMovedFileWithANewCTagButUnchangedContent_andCountItProcessed() {
            delta(null, page(List.of(graphRoot(), folder("f-old", "Old", "root"), folder("f-docs", "Docs", "root"),
                    file("i-1", "spec.pdf", "f-docs")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c-before-move", "Old", List.of("f-old", "root"), CONTENT_HASH, point("p1")));

            var result = sync(null, null);

            assertThat(result.processedCount()).isEqualTo(1);
            verify(index, never()).upsert(anyString(), anyList());
            verify(index).setPayload(eq(COLLECTION), eq(Map.of("pageTitle", "spec.pdf", "attachmentName", "spec.pdf",
                    "documentName", "spec.pdf", "folderPath", "Docs", "folderAncestors", List.of("Docs"),
                    "breadcrumb", "Docs/spec.pdf")), eq(List.of(point("p1"))));
            assertThat(storedFingerprints().get("file:i-1")).isEqualTo(new FileFingerprint("i-1", "spec.pdf", "c-i-1", "e-i-1", "Docs",
                    List.of("f-docs", "root"), CONTENT_HASH, INGESTION_SCHEMA_VERSION, List.of(point("p1"))));
        }

        @Test
        void sync_shouldKeepThePointsOfUnchangedContentUnderANewCTag_withoutAPayloadUpdate_andCountItProcessed() {
            delta(null, page(List.of(file("i-1", "spec.pdf", "root")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c-old", "", List.of("root"), CONTENT_HASH, point("p1")));

            assertThat(sync(null, null).processedCount()).isEqualTo(1);

            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
            verify(index, never()).upsert(anyString(), anyList());
            assertThat(storedFingerprints().get("file:i-1").cTag()).isEqualTo("c-i-1");
        }

        @Test
        void sync_shouldReingestChangedContent_withItsPartsAndFingerprint_andDeleteThePreviousPoints() {
            delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root"), file("i-1", "spec.pdf", "f-docs")),
                    null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c-old", "Docs", List.of("f-docs", "root"), "h", point("p-old")));

            var messages = loggedMessagesOf(SharePointFiles.class, () -> assertThat(sync(null, null).processedCount()).isEqualTo(1));

            var part = onlyIngestedPart();
            assertThat(part).isEqualTo(new Part(DocumentSource.SHAREPOINT, "", "i-1", "spec.pdf", DRIVE, "Docs", List.of("Docs"), null,
                    "i-1", "spec.pdf", "application/pdf", ContentKind.ATTACHMENT, "spec.pdf", "Docs/spec.pdf > page 1 of 1",
                    "Docs/spec.pdf > page 1 of 1\n\nextracted text", 1, 1, 0, Base64.getEncoder().encodeToString(PNG)));
            verify(extractor).extract("spec.pdf", CONTENT);
            verify(index).deleteByIds(COLLECTION, List.of(point("p-old")));
            assertThat(storedFingerprints().get("file:i-1")).isEqualTo(new FileFingerprint("i-1", "spec.pdf", "c-i-1", "e-i-1", "Docs",
                    List.of("f-docs", "root"), CONTENT_HASH, INGESTION_SCHEMA_VERSION, List.of(part.pointId())));
            assertThat(messages).containsExactly("Ingested 1 part(s) of file:i-1 (spec.pdf).");
        }

        @Test
        void sync_shouldStoreAFileWithoutPartsWithoutUpserting() {
            when(extractor.extract(anyString(), any())).thenReturn(new ExtractedDocument(List.of(), 0));
            delta(null, page(List.of(file("i-1", "empty.pdf", "root")), null, NEW_DELTA));

            assertThat(sync(null, null).processedCount()).isEqualTo(1);

            verify(index, never()).upsert(anyString(), anyList());
            assertThat(storedFingerprints().get("file:i-1").pointIds()).isEmpty();
        }

        @Test
        void sync_shouldGiveTheBreadcrumbAndPathsFromTheDriveRoot_withoutASegmentForTheRoot() {
            delta(null, page(List.of(folder("root", "root", null), folder("f-specs", "Specs", "root"),
                    folder("f-archive", "Archive", "f-specs"), file("i-1", "old.pdf", "f-archive")), null, NEW_DELTA));

            sync(null, null);

            var part = onlyIngestedPart();
            assertThat(part.folderPath()).isEqualTo("Specs/Archive");
            assertThat(part.folderAncestors()).containsExactly("Specs", "Specs/Archive");
            assertThat(part.breadcrumb()).startsWith("Specs/Archive/old.pdf");
            assertThat(storedFingerprints().get("file:i-1").folderPath()).isEqualTo("Specs/Archive");
        }

        @Test
        void sync_shouldGiveAFileInTheDriveRootAnEmptyFolderPath() {
            delta(null, page(List.of(graphRoot(), file("i-1", "top.pdf", "root")), null, NEW_DELTA));

            sync(null, null);

            var part = onlyIngestedPart();
            assertThat(part.folderPath()).isEmpty();
            assertThat(part.folderAncestors()).isEmpty();
            assertThat(part.breadcrumb()).isEqualTo("top.pdf > page 1 of 1");
        }
    }

    @Nested
    class Skips {
        @Test
        void sync_shouldSkipAFileOfATypeThatIsNotIngested_beforeItsDownload() {
            when(extractor.skipReason("movie.mp4"))
                    .thenReturn(Optional.of(new SkipReason("attachments of type 'mp4' are not ingested", false)));
            delta(null, page(List.of(file("i-1", "movie.mp4", "root")), null, NEW_DELTA));

            var messages = loggedMessagesOf("org.quaia.rag.sync", () -> assertThat(sync(null, null).status()).isEqualTo(
                    SyncStatus.COMPLETED));

            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
            assertThat(messages).contains("""
                    Skipping SharePoint item i-1 in drive drive-1: file:i-1 (movie.mp4): attachments of type 'mp4' are not \
                    ingested""", "SharePoint sync for drive drive-1 finished (completed): 0 processed, 1 skipped, 0 failed, 0 deleted.");
        }

        @Test
        void sync_shouldSkipAFileThatNeedsTheUnconfiguredConversionService_withAnError_butCompleteTheRun() {
            when(extractor.skipReason("book.xlsx")).thenReturn(Optional.of(new SkipReason("'.xlsx' needs the service", true)));
            delta(null, page(List.of(file("i-1", "book.xlsx", "root")), null, NEW_DELTA));

            var lines = loggedLinesOf(SharePointFiles.class, () -> assertThat(sync(null, null).status()).isEqualTo(SyncStatus.COMPLETED));

            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
            assertThat(lines).containsExactly(
                    "ERROR Skipping SharePoint item i-1 in drive drive-1: file:i-1 (book.xlsx): '.xlsx' needs the service");
        }

        @Test
        void sync_shouldSkipAPasswordProtectedFile_withAWarning_withoutStoringOrFailingIt() {
            when(extractor.extract(eq("locked.docx"), any())).thenThrow(new ProtectedDocumentException());
            delta(null, page(List.of(file("i-1", "locked.docx", "root")), null, NEW_DELTA));

            var lines = loggedLinesOf(SharePointFiles.class, () -> assertThat(sync(null, null)).isEqualTo(
                    new SyncResult(SyncStatus.COMPLETED, 0)));

            verify(index, never()).upsert(anyString(), anyList());
            assertThat(lines).containsExactly(
                    "WARN Skipping SharePoint item i-1 in drive drive-1: file:i-1 (locked.docx): it is password-protected");
        }

        @Test
        void sync_shouldSkipAFileListedOverTheLimit_beforeItsDownload() {
            environment = Map.of("RAG_MAX_ATTACHMENT_BYTES", "10");
            delta(null, page(List.of(file("i-big", "huge.pdf", "root", 99_999, "c")), null, NEW_DELTA));

            var messages = loggedMessagesOf("org.quaia.rag.sync", () -> assertThat(sync(null, null).status()).isEqualTo(
                    SyncStatus.COMPLETED));

            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
            assertThat(messages).contains(
                    "Skipping SharePoint item i-big in drive drive-1: file:i-big (huge.pdf) is 99999 bytes, exceeding the 10-byte limit");
        }

        @Test
        void sync_shouldSkipAFileThatOnlyItsDownloadShowsOverTheLimit_readingAtMostOneByteMore_andStillAdvanceTheDeltaLink() {
            environment = Map.of("RAG_MAX_ATTACHMENT_BYTES", "10");
            when(graph.downloadItem(DRIVE, "i-big", 11)).thenReturn(new byte[11]);
            delta(null, page(List.of(file("i-big", "huge.pdf", "root", 0, "c")), null, NEW_DELTA));

            var messages = loggedMessagesOf("org.quaia.rag.sync", () -> assertThat(sync(null, null).status()).isEqualTo(
                    SyncStatus.COMPLETED));

            verify(index, never()).upsert(anyString(), anyList());
            assertThat(messages).contains("""
                    Skipping SharePoint item i-big in drive drive-1: file:i-big (huge.pdf) is 11 bytes once downloaded, exceeding the \
                    10-byte limit""");
            assertThat(state().deltaLink()).isEqualTo(NEW_DELTA);
        }
    }

    @Nested
    class FailureIsolation {
        @Test
        void sync_shouldGoOnAfterAFailingFile_countIt_andKeepTheStoredDeltaLink() {
            saveState(STORED_DELTA, Map.of());
            delta(STORED_DELTA, page(List.of(folder("root", "", null), file("i-bad", "bad.pdf", "root"), file("i-ok", "ok.pdf", "root")),
                    null, NEW_DELTA));
            when(graph.downloadItem(eq(DRIVE), eq("i-bad"), anyInt())).thenThrow(new IllegalStateException("download failed"));

            var messages = loggedMessagesOf(SharePointSync.class, () -> assertThat(sync(null, null)).isEqualTo(
                    new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 1)));

            assertThat(ingestedParts()).extracting(Part::attachmentId).containsExactly("i-ok");
            assertThat(state().deltaLink()).isEqualTo(STORED_DELTA);
            assertThat(messages).contains("Failed to sync SharePoint item i-bad in drive drive-1: download failed",
                    "SharePoint sync for drive drive-1 finished (completed_with_errors): 1 processed, 0 skipped, 1 failed, 0 deleted.");
        }

        @Test
        void sync_shouldCountAFileWhoseExtractionFails_asFailed() {
            when(extractor.extract(eq("broken.pdf"), any())).thenThrow(new UncheckedIOException(new IOException("conversion failed")));
            delta(null, page(List.of(file("i-1", "broken.pdf", "root")), null, NEW_DELTA));

            assertThat(sync(null, null)).isEqualTo(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 0));
            assertThat(state().deltaLink()).isNull();
        }

        @Test
        void sync_shouldThrowTheCancellation_andKeepTheInterrupt_withoutAFailureOrALaterWrite_whenTheRunIsCancelledDuringAFile() {
            delta(null, page(List.of(file("i-1", "first.pdf", "root"), file("i-2", "second.pdf", "root")), null, NEW_DELTA));
            var extracting = new CountDownLatch(1);
            var neverReleased = new CountDownLatch(1);
            when(extractor.extract(eq("first.pdf"), any())).thenAnswer(call -> {
                extracting.countDown();
                try {
                    neverReleased.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("The conversion was interrupted", e);
                }
                return new ExtractedDocument(List.of(new PageContent("t", null)), 1);
            });
            var failure = new AtomicReference<Throwable>();
            var interrupted = new AtomicReference<Boolean>();
            var finished = new CountDownLatch(1);

            var messages = loggedMessagesOf("org.quaia.rag.sync", () -> {
                try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    var run = executor.submit(() -> {
                        failure.set(catchThrowable(() -> sync(null, null)));
                        interrupted.set(Thread.currentThread().isInterrupted());
                        finished.countDown();
                    });
                    assertThat(awaitUninterruptibly(extracting, 5, TimeUnit.SECONDS)).isTrue();
                    run.cancel(true);
                    assertThat(awaitUninterruptibly(finished, 5, TimeUnit.SECONDS)).isTrue();
                }
            });

            assertThat(failure.get()).isInstanceOf(CancellationException.class)
                    .hasMessage("The sync of SharePoint item i-1 was cancelled.")
                    .cause().hasMessage("The conversion was interrupted");
            assertThat(interrupted.get()).isTrue();
            assertThat(messages).noneMatch(message -> message.startsWith("Failed to sync SharePoint item"));
            verify(graph, never()).downloadItem(eq(DRIVE), eq("i-2"), anyInt());
            verify(index, never()).upsert(anyString(), anyList());
            assertThat(states.cursor(SCOPE, DriveState.class)).isEmpty();
        }

        @Test
        void sync_shouldRethrowAnErrorOfAFileUnchanged() {
            delta(null, page(List.of(file("i-1", "deep.pdf", "root")), null, NEW_DELTA));
            var error = new StackOverflowError("deep");
            when(extractor.extract(eq("deep.pdf"), any())).thenThrow(error);

            assertThat(catchThrowable(() -> sync(null, null))).isSameAs(error);
            assertThat(states.cursor(SCOPE, DriveState.class)).isEmpty();
        }

        @Test
        void sync_shouldLeaveTheDeletionsOutOfTheProcessedCount() {
            delta(null, page(List.of(file("i-1", "new.pdf", "root"), deleted(file("i-2", "gone.pdf", "root"))), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-2", "gone.pdf", "c", "", List.of("root"), "h", point("p2")));
            storeFingerprint(fingerprint("i-3", "vanished.pdf", "c", "", List.of("root"), "h", point("p3")));

            var messages = loggedMessagesOf(SharePointSync.class, () -> assertThat(sync(null, null).processedCount()).isEqualTo(1));

            assertThat(messages).contains("""
                    SharePoint sync for drive drive-1 finished (completed): 1 processed, 0 skipped, 0 failed, 2 deleted.""");
        }
    }

    @Nested
    class Deletions {
        @Test
        void sync_shouldDeleteThePointsAndFingerprintOfADeletedFile() {
            delta(null, page(List.of(folder("root", "", null), deleted(file("i-1", "gone.pdf", "root"))), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "gone.pdf", "c", "", List.of(), "h", point("p1")));

            sync(null, null);

            verify(index).deleteByIds(COLLECTION, List.of(point("p1")));
            assertThat(storedFingerprints()).isEmpty();
        }

        @Test
        void sync_shouldDeleteEveryStoredFileBelowADeletedFolder_inAnIncrementalRun() {
            saveState(STORED_DELTA, Map.of());
            delta(STORED_DELTA, page(List.of(folder("root", "", null), deleted(folder("f-docs", "Docs", "root"))), null, "d"));
            storeFingerprint(fingerprint("i-in", "in.pdf", "c", "Docs", List.of("f-docs"), "h", point("p-in")));
            storeFingerprint(fingerprint("i-out", "out.pdf", "c", "Other", List.of("f-other"), "h", point("p-out")));

            sync(null, null);

            verify(index).deleteByIds(COLLECTION, List.of(point("p-in")));
            verify(index, never()).deleteByIds(COLLECTION, List.of(point("p-out")));
            assertThat(storedFingerprints()).containsOnlyKeys("file:i-out");
        }

        @Test
        void sync_shouldDeleteAFolderReportedDeletedWithItsFolderFacet_andDropItFromTheTree() {
            saveState(STORED_DELTA, Map.of("f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(deletedWithFacet(folder("f-docs", "Docs", "root"))), null, "d"));
            storeFingerprint(fingerprint("i-in", "in.pdf", "c", "Docs", List.of("f-docs"), "h", point("p-in")));

            sync(null, null);

            verify(index).deleteByIds(COLLECTION, List.of(point("p-in")));
            assertThat(state().folders()).doesNotContainKey("f-docs");
        }

        @Test
        void sync_shouldReadAFingerprintStoredWithoutListsAsHavingNone_andReconcileIt() {
            fingerprints.save(SCOPE, "file:i-old", Map.of("itemId", "i-old"));

            sync(null, null);

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints()).isEmpty();
        }

        @Test
        void sync_shouldFail_whenAStoredFingerprintHasNoItemId() {
            fingerprints.save(SCOPE, "file:i-old", Map.of("name", "old.pdf"));

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("A stored SharePoint fingerprint has no itemId");
            assertThat(states.cursor(SCOPE, DriveState.class)).isEmpty();
        }

        @Test
        void sync_shouldDeleteOnlyTheFingerprint_ofADeletedFileWithoutPoints() {
            delta(null, page(List.of(deleted(file("i-1", "gone.pdf", "root"))), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "gone.pdf", "c", "", List.of(), "h"));

            sync(null, null);

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints()).isEmpty();
        }
    }

    @Nested
    class LocationRepair {
        @Test
        void sync_shouldRefreshThePayloadOfTheUnreportedFilesOfARenamedFolder() {
            saveState(STORED_DELTA, Map.of("root", new Folder("", null), "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(folder("f-docs", "Specs", "root")), null, "d"));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c", "Docs", List.of("f-docs", "root"), "h", point("p1")));

            sync(null, null);

            verify(index).setPayload(COLLECTION, Map.of("pageTitle", "spec.pdf", "attachmentName", "spec.pdf",
                    "documentName", "spec.pdf", "folderPath", "Specs", "folderAncestors", List.of("Specs"),
                    "breadcrumb", "Specs/spec.pdf"), List.of(point("p1")));
            var saved = storedFingerprints().get("file:i-1");
            assertThat(saved.folderPath()).isEqualTo("Specs");
            assertThat(saved.ancestorIds()).containsExactly("f-docs", "root");
            assertThat(saved.cTag()).isEqualTo("c");
        }

        @Test
        void sync_shouldRepairAPathStoredWithTheRootSegment_withoutReembedding() {
            saveState(STORED_DELTA, Map.of("root", new Folder("root", null), "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(), null, "d"));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c", "root/Docs", List.of("f-docs", "root"), "h", point("p1")));

            sync(null, null);

            verify(index, never()).upsert(anyString(), anyList());
            verify(index).setPayload(COLLECTION, Map.of("pageTitle", "spec.pdf", "attachmentName", "spec.pdf",
                    "documentName", "spec.pdf", "folderPath", "Docs", "folderAncestors", List.of("Docs"),
                    "breadcrumb", "Docs/spec.pdf"), List.of(point("p1")));
            assertThat(storedFingerprints().get("file:i-1").folderPath()).isEqualTo("Docs");
        }

        @Test
        void sync_shouldRepairAFingerprintStoredWithoutAFolderPath() {
            saveState(STORED_DELTA, Map.of("root", new Folder("", null), "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(), null, "d"));
            storeFingerprint(fingerprint("i-1", null, "c", null, List.of("f-docs", "root"), "h", point("p1")));

            sync(null, null);

            verify(index).setPayload(COLLECTION, Map.of("pageTitle", "", "attachmentName", "", "documentName", "",
                    "folderPath", "Docs", "folderAncestors", List.of("Docs"), "breadcrumb", "Docs/"), List.of(point("p1")));
        }

        @Test
        void sync_shouldRepairAFileWhoseStoredAncestorsDiffer_evenWhenItsFolderPathMatches() {
            saveState(STORED_DELTA, Map.of("root", new Folder("", null), "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(), null, "d"));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c", "Docs", List.of("f-docs"), "h", point("p1")));

            sync(null, null);

            verify(index).setPayload(COLLECTION, Map.of("pageTitle", "spec.pdf", "attachmentName", "spec.pdf",
                    "documentName", "spec.pdf", "folderPath", "Docs", "folderAncestors", List.of("Docs"),
                    "breadcrumb", "Docs/spec.pdf"), List.of(point("p1")));
            assertThat(storedFingerprints().get("file:i-1").ancestorIds()).containsExactly("f-docs", "root");
        }

        @Test
        void sync_shouldLeaveAFileWhoseStoredLocationStillMatches() {
            saveState(STORED_DELTA, Map.of("root", new Folder("root", null), "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(), null, "d"));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c", "Docs", List.of("f-docs", "root"), "h", point("p1")));

            sync(null, null);

            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
        }

        @Test
        void sync_shouldRepairTheFilesOfAFolderMovedUnderAnotherParent() {
            saveState(STORED_DELTA, Map.of("root", new Folder("", null), "f-specs", new Folder("Specs", "root"),
                    "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(folder("f-docs", "Docs", "f-specs")), null, "d"));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c", "Docs", List.of("f-docs", "root"), "h", point("p1")));

            sync(null, null);

            verify(index).setPayload(COLLECTION, Map.of("pageTitle", "spec.pdf", "attachmentName", "spec.pdf",
                    "documentName", "spec.pdf", "folderPath", "Specs/Docs", "folderAncestors", List.of("Specs", "Specs/Docs"),
                    "breadcrumb", "Specs/Docs/spec.pdf"), List.of(point("p1")));
            assertThat(storedFingerprints().get("file:i-1").ancestorIds()).containsExactly("f-docs", "f-specs", "root");
        }

        @Test
        void sync_shouldDeleteRatherThanRepairTheFilesOfADeletedFolder() {
            saveState(STORED_DELTA, Map.of("root", new Folder("root", null), "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(deleted(folder("f-docs", "Docs", "root"))), null, "d"));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c", "root/Docs", List.of("f-docs", "root"), "h", point("p1")));

            sync(null, null);

            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
            verify(index).deleteByIds(COLLECTION, List.of(point("p1")));
        }
    }

    @Nested
    class StoredShapes {
        @Test
        void sync_shouldReadTheFingerprintsAndTheStateInTheStoredShape() {
            var fingerprint = new LinkedHashMap<String, Object>();
            fingerprint.put("itemId", "i-1");
            fingerprint.put("name", "spec.pdf");
            fingerprint.put("ctag", "c-i-1");
            fingerprint.put("etag", "e-i-1");
            fingerprint.put("folderPath", "Docs");
            fingerprint.put("ancestorIds", List.of("f-docs", "root"));
            fingerprint.put("contentHash", "h");
            fingerprint.put("schemaVersion", 3);
            fingerprint.put("pointIds", List.of(point("p1").toString()));
            fingerprints.save(SCOPE, "file:i-1", fingerprint);
            states.save(SCOPE, Map.of("deltaLink", STORED_DELTA, "folders", Map.of("root", folderFields("", null),
                    "f-docs", folderFields("Docs", "root"))));
            delta(STORED_DELTA, page(List.of(file("i-1", "spec.pdf", "f-docs")), null, NEW_DELTA));

            assertThat(sync(null, null).processedCount()).isZero();

            verify(graph, never()).deltaPage(DRIVE, null);
            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
            assertThat(storedFingerprints().get("file:i-1").pointIds()).containsExactly(point("p1"));
        }

        @Test
        void sync_shouldWriteTheFingerprintAndTheStateInTheStoredShape() {
            delta(null, page(List.of(graphRoot(), folder("f-docs", "Docs", "root"), file("i-1", "spec.pdf", "f-docs")), null,
                    NEW_DELTA));

            sync(null, null);

            var fingerprint = fingerprints.loadScope(SCOPE, JsonNode.class).get("file:i-1");
            assertThat(fingerprint.fieldNames()).toIterable().containsExactly("kind", "scope", "itemKey", "itemId", "name", "ctag",
                    "etag", "folderPath", "ancestorIds", "contentHash", "schemaVersion", "pointIds");
            assertThat(fingerprint.path("ctag").asText()).isEqualTo("c-i-1");
            assertThat(fingerprint.path("schemaVersion").asInt()).isEqualTo(INGESTION_SCHEMA_VERSION);
            assertThat(fingerprint.path("pointIds").get(0).isTextual()).isTrue();
            var state = states.cursor(SCOPE, JsonNode.class).orElseThrow();
            assertThat(state.fieldNames()).toIterable().containsExactly("kind", "scope", "deltaLink", "folders");
            assertThat(state.path("deltaLink").asText()).isEqualTo(NEW_DELTA);
            assertThat(state.path("folders").path("root").toString()).isEqualTo("{\"name\":\"root\",\"parent\":null}");
            assertThat(state.path("folders").path("f-docs").toString()).isEqualTo("{\"name\":\"Docs\",\"parent\":\"root\"}");
        }
    }

    @Nested
    class LockChecks {
        @Test
        void sync_shouldStopBeforeAFile_whenTheLockWasTakenOverDuringTheEnumeration() {
            delta(null, page(List.of(file("i-1", "spec.pdf", "root")), null, NEW_DELTA));
            var listing = page(List.of(file("i-1", "spec.pdf", "root")), null, NEW_DELTA);
            when(graph.deltaPage(DRIVE, null)).thenAnswer(locks.takeOverAndAnswer(listing));

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            verify(graph, never()).downloadItem(anyString(), anyString(), anyInt());
            assertThat(states.cursor(SCOPE, DriveState.class)).isEmpty();
        }

        @Test
        void sync_shouldNotUpsert_whenTheLockWasTakenOverDuringTheExtraction() {
            delta(null, page(List.of(file("i-1", "spec.pdf", "root")), null, NEW_DELTA));
            var extracted = new ExtractedDocument(List.of(new PageContent("t", null)), 1);
            when(extractor.extract(anyString(), any())).thenAnswer(locks.takeOverAndAnswer(extracted));

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            verify(index, never()).upsert(anyString(), anyList());
        }

        @Test
        void sync_shouldNotDeleteTheStalePoints_whenTheLockWasTakenOverDuringTheUpsert() {
            delta(null, page(List.of(file("i-1", "spec.pdf", "root")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c-old", "", List.of("root"), "h", point("p-old")));
            doAnswer(call -> locks.takeOver()).when(index).upsert(anyString(), anyList());

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints().get("file:i-1").cTag()).isEqualTo("c-old");
        }

        @Test
        void sync_shouldNotSaveTheFingerprint_whenTheLockWasTakenOverDuringTheStalePointDeletion() {
            delta(null, page(List.of(file("i-1", "spec.pdf", "root")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c-old", "", List.of("root"), "h", point("p-old")));
            doAnswer(call -> locks.takeOver()).when(index).deleteByIds(anyString(), anyList());

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            assertThat(storedFingerprints().get("file:i-1").cTag()).isEqualTo("c-old");
        }

        @Test
        void sync_shouldNotSaveTheFingerprintOfUnchangedContent_whenTheLockWasTakenOverDuringTheDownload() {
            delta(null, page(List.of(file("i-1", "spec.pdf", "root")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c-old", "", List.of("root"), CONTENT_HASH, point("p1")));
            when(graph.downloadItem(eq(DRIVE), eq("i-1"), anyInt())).thenAnswer(locks.takeOverAndAnswer(CONTENT));

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            assertThat(storedFingerprints().get("file:i-1").cTag()).isEqualTo("c-old");
        }

        @Test
        void sync_shouldNotUpdateThePayload_whenTheLockWasTakenOverBeforeARepair() {
            saveState(STORED_DELTA, Map.of("root", new Folder("", null), "f-docs", new Folder("Docs", "root")));
            delta(STORED_DELTA, page(List.of(folder("f-docs", "Specs", "root")), null, "d"));
            storeFingerprint(fingerprint("i-1", "spec.pdf", "c", "Docs", List.of("f-docs", "root"), "h", point("p1")));
            var renamedFolder = page(List.of(folder("f-docs", "Specs", "root")), null, "d");
            when(graph.deltaPage(DRIVE, STORED_DELTA)).thenAnswer(locks.takeOverAndAnswer(renamedFolder));

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
        }

        @Test
        void sync_shouldNotDeleteADeletedItemsPoints_whenTheLockWasTakenOverDuringTheEnumeration() {
            var items = List.of(deleted(file("i-1", "gone.pdf", "root")));
            storeFingerprint(fingerprint("i-1", "gone.pdf", "c", "", List.of(), "h", point("p1")));
            when(graph.deltaPage(DRIVE, null)).thenAnswer(locks.takeOverAndAnswer(page(items, null, NEW_DELTA)));

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints()).containsKey("file:i-1");
        }

        @Test
        void sync_shouldNotReconcile_whenTheLockWasTakenOverAfterTheLastFile() {
            when(extractor.skipReason("movie.mp4")).thenReturn(Optional.of(new SkipReason("not ingested", false)));
            delta(null, page(List.of(file("i-1", "movie.mp4", "root")), null, NEW_DELTA));
            storeFingerprint(fingerprint("i-gone", "gone.pdf", "c", "", List.of(), "h", point("p-gone")));
            when(extractor.skipReason("movie.mp4")).thenAnswer(locks.takeOverAndAnswer(Optional.of(new SkipReason("not ingested", false))));

            assertThatThrownBy(() -> sync(null, null)).isInstanceOf(LockLostException.class);

            verify(index, never()).deleteByIds(anyString(), anyList());
        }
    }

    @Test
    void sync_shouldFailTheRun_whenTheGraphCredentialsAreMissing() {
        var config = new RagSyncConfig(environment(Map.of()));
        var sync = new SharePointSync(config, () -> index, () -> metadata.mock, extractor, () -> new GraphClient(config.sharePoint()));

        assertThatThrownBy(() -> sync.sync(new SharePointSyncRequest(DRIVE, null, null), lock)).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("SharePoint access requires SHAREPOINT_");
    }

    @Test
    void sync_shouldLogTheStartWithTheFolderOrTheRoot() {
        var driveMessages = loggedMessagesOf(SharePointSync.class, () -> sync(null, null));
        delta(null, page(List.of(folder("root", "", null), folder("f-docs", "Docs", "root")), null, NEW_DELTA));
        var folderMessages = loggedMessagesOf(SharePointSync.class, () -> sync("Docs", null));

        assertThat(driveMessages.getFirst()).isEqualTo("Starting SharePoint sync for drive drive-1 (folder: root).");
        assertThat(folderMessages.getFirst()).isEqualTo("Starting SharePoint sync for drive drive-1 (folder: Docs).");
    }

    @Test
    void source_shouldBeSharePoint() {
        assertThat(sharePointSync().source()).isEqualTo(SyncSource.SHAREPOINT);
    }

    private SyncResult sync(@Nullable String folderPath, @Nullable String namePattern) {
        return sharePointSync().sync(new SharePointSyncRequest(DRIVE, folderPath, namePattern), lock);
    }

    private SharePointSync sharePointSync() {
        return new SharePointSync(new RagSyncConfig(environment(environment)), () -> index, () -> metadata.mock, extractor, () -> graph);
    }

    private static Map<String, Object> folderFields(String name, @Nullable String parent) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("name", name);
        fields.put("parent", parent);
        return fields;
    }

    // The client alone raises it, so a test double stands for a refused or expired link.
    private static DeltaResyncRequiredException resyncRequired(String message) {
        var exception = mock(DeltaResyncRequiredException.class);
        when(exception.getMessage()).thenReturn(message);
        return exception;
    }

    private void delta(@Nullable String link, DeltaPage page) {
        when(graph.deltaPage(DRIVE, link)).thenReturn(page);
    }

    private static DeltaPage page(List<DriveItem> items, @Nullable String nextLink, @Nullable String deltaLink) {
        return new DeltaPage(items, nextLink, deltaLink);
    }

    private void saveState(@Nullable String deltaLink, Map<String, Folder> folders) {
        states.save(SCOPE, new DriveState(deltaLink, new LinkedHashMap<>(folders)));
    }

    private DriveState state() {
        return states.cursor(SCOPE, DriveState.class).orElseThrow();
    }

    private void storeFingerprint(FileFingerprint fingerprint) {
        fingerprints.save(SCOPE, FileFingerprint.itemKey(fingerprint.itemId()), fingerprint);
    }

    private Map<String, FileFingerprint> storedFingerprints() {
        return fingerprints.loadScope(SCOPE, FileFingerprint.class);
    }

    private List<Part> ingestedParts() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IndexedRecord>> records = ArgumentCaptor.forClass(List.class);
        verify(index, atLeast(0)).upsert(eq(COLLECTION), records.capture());
        var parts = new ArrayList<Part>();
        for (var batch : records.getAllValues()) {
            batch.forEach(indexedRecord -> parts.add((Part) indexedRecord.payload()));
        }
        return parts;
    }

    private Part onlyIngestedPart() {
        assertThat(ingestedParts()).hasSize(1);
        return ingestedParts().getFirst();
    }

    private static FileFingerprint fingerprint(String itemId, @Nullable String name, @Nullable String cTag, @Nullable String folderPath,
                                               List<String> ancestorIds, String contentHash, PointId... pointIds) {
        return new FileFingerprint(itemId, name, cTag, "e-%s".formatted(itemId), folderPath, ancestorIds, contentHash, 1,
                Arrays.asList(pointIds));
    }

    private static PointId point(String name) {
        return PointId.of(UUID.nameUUIDFromBytes(name.getBytes(UTF_8)));
    }

    private static DriveItem file(String id, String name, String parentId) {
        return file(id, name, parentId, 100, "c-%s".formatted(id));
    }

    private static DriveItem file(String id, String name, String parentId, long size, @Nullable String cTag) {
        return new DriveItem(id, name, size, cTag, "e-%s".formatted(id), "application/pdf", true, false, false, false, parentId, DRIVE);
    }

    private static DriveItem folder(String id, String name, @Nullable String parentId) {
        return new DriveItem(id, name, 0, null, null, null, false, true, false, false, parentId, DRIVE);
    }

    private static DriveItem graphRoot() {
        return new DriveItem("root", "root", 0, null, null, null, false, true, false, true, null, DRIVE);
    }

    private static DriveItem deleted(DriveItem item) {
        return new DriveItem(item.id(), item.name(), item.size(), item.cTag(), item.eTag(), null, false, false, true, false,
                item.parentId(), item.parentDriveId());
    }

    private static DriveItem deletedWithFileFacet(DriveItem file) {
        return new DriveItem(file.id(), file.name(), file.size(), file.cTag(), file.eTag(), file.mimeType(), true, false, true, false,
                file.parentId(), DRIVE);
    }

    private static DriveItem deletedWithFacet(DriveItem folder) {
        return new DriveItem(folder.id(), folder.name(), 0, null, null, null, false, true, true, false, folder.parentId(), DRIVE);
    }

    @Nested
    class FolderTreeTests {
        private static final FolderTree TREE = treeOf(
                "root", new Folder("root", null),
                "f-specs", new Folder("Specs", "root"),
                "f-archive", new Folder("Archive", "f-specs"));

        @Test
        void ancestorIds_shouldListTheFoldersAboveAnItem_nearestFirst_upToTheRoot() {
            assertThat(TREE.ancestorIds("f-archive")).containsExactly("f-archive", "f-specs", "root");
        }

        @Test
        void ancestorIds_shouldKeepAParentTheTreeDoesNotKnow_andStopThere() {
            assertThat(TREE.ancestorIds("f-unknown")).containsExactly("f-unknown");
        }

        @Test
        void ancestorIds_shouldBeEmpty_forAnItemWithoutAParent() {
            assertThat(TREE.ancestorIds(null)).isEmpty();
            assertThat(TREE.ancestorIds("")).isEmpty();
        }

        @Test
        @Timeout(5)
        void ancestorIds_shouldStopWhereACycleWouldRepeatAFolder() {
            var cyclic = treeOf("f-a", new Folder("A", "f-b"), "f-b", new Folder("B", "f-a"));

            assertThat(cyclic.ancestorIds("f-a")).containsExactly("f-a", "f-b");
        }

        @Test
        void folderPath_shouldJoinTheNamesFromTheDriveRoot_withoutASegmentForTheRootWhateverItsName() {
            assertThat(TREE.folderPath("f-archive")).isEqualTo("Specs/Archive");
            assertThat(TREE.folderPath("root")).isEmpty();
        }

        @Test
        void folderPath_shouldGiveAFolderWithAnEmptyParentNoSegment_andAnUnknownFolderNone() {
            var tree = treeOf("f-orphan", new Folder("Orphan", ""), "f-child", new Folder("Child", "f-orphan"));

            assertThat(tree.folderPath("f-child")).isEqualTo("Child");
            assertThat(tree.folderPath("f-unknown")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"Specs/Archive", "/Specs/Archive/", "Specs//Archive"})
        void resolve_shouldFindTheFolderWhoseNonEmptySegmentsFromTheRootEqualThePaths(String path) {
            assertThat(TREE.resolve(path)).contains("f-archive");
        }

        @Test
        void resolve_shouldFindNothing_whenThePathNamesTheRootAsASegment_orAFolderTheTreeLacks() {
            assertThat(TREE.resolve("root/Specs")).isEmpty();
            assertThat(TREE.resolve("Docs")).isEmpty();
        }

        @Test
        void resolve_shouldTakeTheFirstMatchingFolderInTheTreesOrder() {
            var tree = treeOf("root", new Folder("", null), "f-first", new Folder("Docs", "root"), "f-second", new Folder("Docs", "root"));

            assertThat(tree.resolve("Docs")).contains("f-first");
        }

        @Test
        @Timeout(5)
        void resolve_shouldFindNoFolder_inACyclicTree_insteadOfHanging() {
            var cyclic = treeOf("f-a", new Folder("A", "f-b"), "f-b", new Folder("B", "f-a"));

            assertThat(cyclic.resolve("Docs")).isEmpty();
        }

        @Test
        void merged_shouldReplaceAndAddTheUpdatedFolders_keepTheirFirstPosition_andLeaveOutTheRemovedOnes() {
            var merged = TREE.merged(Map.of("f-specs", new Folder("Specifications", "root"), "f-new", new Folder("New", "root")),
                    List.of("f-archive"));

            assertThat(merged.folders()).containsExactly(Map.entry("root", new Folder("root", null)),
                    Map.entry("f-specs", new Folder("Specifications", "root")), Map.entry("f-new", new Folder("New", "root")));
            assertThat(TREE.folders()).containsKey("f-archive");
        }

        @Test
        void contains_shouldTellAKnownFolder() {
            assertThat(TREE.contains("f-specs")).isTrue();
            assertThat(TREE.contains("f-unknown")).isFalse();
            assertThat(TREE.contains(null)).isFalse();
        }

        @Test
        void folder_shouldReadAMissingNameAsEmpty() {
            assertThat(new Folder(null, "root").name()).isEmpty();
        }

        private static FolderTree treeOf(Object... idsAndFolders) {
            var folders = new LinkedHashMap<String, Folder>();
            for (int index = 0; index < idsAndFolders.length; index += 2) {
                folders.put((String) idsAndFolders[index], (Folder) idsAndFolders[index + 1]);
            }
            return new FolderTree(folders);
        }
    }
}
