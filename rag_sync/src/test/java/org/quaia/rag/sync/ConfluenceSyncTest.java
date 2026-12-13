// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import jakarta.inject.Provider;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.clients.confluence.ConfluenceClient;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluencePage;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.HasId;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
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
import org.quaia.core.manager.BudgetManager;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.content.PageMarkdown;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.extraction.DocumentExtractor.SkipReason;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;
import org.slf4j.MDC;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;
import org.quaia.rag.sync.JiraSync.SyncCursor;
import org.quaia.rag.sync.SourceSync.SyncResult;
import org.quaia.rag.sync.confluence.ConfluencePages.ConfluenceFingerprint;

import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static com.github.tomakehurst.wiremock.client.WireMock.badRequest;
import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.clients.vector.DocumentPage.ContentKind.PAGE_BODY;
import static org.quaia.core.utils.JsonMappers.toJson;

class ConfluenceSyncTest {
    private static final SyncScope SCOPE = new SyncScope("confluence", "DEV");
    private static final String COLLECTION = "confluence_documents";
    private static final InstantSource CLOCK = InstantSource.fixed(Instant.parse("2026-11-16T08:00:30.750Z"));
    private static final String SPACE_PAGES = "/wiki/api/v2/spaces/555/pages";
    private static final String PAGE = "/wiki/api/v2/pages/";
    private static final String HOME_LINK = "/spaces/DEV/pages/111";
    private static final String HELLO = "<p>Hello.</p>";
    private static final String RECORD_PREFIX = "sync-fingerprint-confluence:DEV-";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ConfluenceSyncRequest SPACE = new ConfluenceSyncRequest("DEV", null, null, false);
    private static final ConfluenceSyncRequest ATTACHMENTS_ONLY = new ConfluenceSyncRequest("DEV", null, null, true);
    private static final ConfluenceSyncRequest PAGE_111 = new ConfluenceSyncRequest("DEV", 111L, null, false);

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final VectorIndex index = mock(VectorIndex.class);
    private final DocumentExtractor extractor = mock(DocumentExtractor.class);
    private final BudgetManager budgetManager = new BudgetManager(new AgentConfig());
    private final FingerprintStore fingerprints = new FingerprintStore(metadata.mock);
    private final SyncStateStore cursors = new SyncStateStore(metadata.mock);
    private final TestLocks locks = new TestLocks(metadata.mock, SCOPE);
    private final Map<String, String> environment = new HashMap<>();
    private WireMockServer confluence;
    private final HeldLock lock = locks.lock();

    @BeforeEach
    void setUp() {
        confluence = new WireMockServer(wireMockConfig().dynamicPort());
        confluence.start();
        environment.put("CONFLUENCE_URL", "%s/".formatted(confluence.baseUrl()));
        environment.put("CONFLUENCE_USERNAME", "qa@example.com");
        environment.put("CONFLUENCE_API_TOKEN", "confluence-token");
        environment.put("RAG_CONFLUENCE_MAX_RETRIES", "1");
        confluence.stubFor(get(urlPathEqualTo("/wiki/api/v2/spaces")).withQueryParam("keys", equalTo("DEV"))
                .willReturn(okJson("{\"results\": [{\"id\": \"555\", \"key\": \"DEV\"}], \"_links\": {}}")));
        confluence.stubFor(get(urlPathMatching("/wiki/api/v2/pages/[^/]+/attachments")).atPriority(10)
                .willReturn(okJson("{\"results\": []}")));
        when(index.hasPoints(anyString(), any())).thenReturn(true);
        when(extractor.skipReason(anyString())).thenReturn(Optional.empty());
        when(extractor.extract(anyString(), any())).thenAnswer(call -> singlePage(new String(call.<byte[]>getArgument(1), UTF_8)));
    }

    @AfterEach
    void stopConfluence() {
        confluence.stop();
    }

    @Nested
    class Listing {

        @Test
        void sync_shouldReadTheScopedPageOnceWithItsBody_andSyncOnlyThatPage() {
            pageReads("111", page("111", "Home", 3, "<p>Scoped.</p>", HOME_LINK, "555"));

            var result = sync(PAGE_111);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            confluence.verify(1, getRequestedFor(urlPathEqualTo(pagePath("111"))));
            confluence.verify(0, getRequestedFor(urlPathEqualTo(SPACE_PAGES)));
            assertThat(upsertedParts()).extracting(Part::pageId).containsOnly("111");
        }

        @Test
        void sync_shouldReportErrorsAndDeleteNothing_whenTheScopedPageBelongsToAnotherSpace() {
            pageReads("111", page("111", "Home", 3, HELLO, HOME_LINK, "999"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash", pointId("p-111")));

            var logged = syncLogging(PAGE_111);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 0));
            assertThat(logged.messages()).contains(
                    "Listing pages for space DEV failed; the run will delete nothing: page 111 does not belong to space DEV.",
                    "Listing for scope confluence:DEV was incomplete; nothing is deleted this run.");
            assertThat(storedFingerprints()).containsKey("page:111");
            verify(index, never()).deleteByFilter(anyString(), any());
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
        }

        @Test
        void sync_shouldRemoveOnlyTheScopedPageAndItsAttachments_whenTheScopedPageIsGone() {
            confluence.stubFor(get(urlPathEqualTo(pagePath("111"))).willReturn(notFound()));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash", pointId("p-111")));
            fingerprints.save(SCOPE, "attachment:att-9", attachmentFingerprint("att-9", "guide.md", 1, "hash", pointId("p-att-9")));
            fingerprints.save(SCOPE, "page:222", pageFingerprint(4, "hash", pointId("p-222")));
            fingerprints.save(SCOPE, "attachment:att-8", withPageId(attachmentFingerprint("att-8", "other.md", 1, "hash",
                    pointId("p-att-8")), "222"));

            var result = sync(PAGE_111);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 2));
            assertThat(removals()).containsExactlyInAnyOrder(removal(pointId("p-111")), removal(pointId("p-att-9")));
            assertThat(storedFingerprints()).containsOnlyKeys("page:222", "attachment:att-8");
        }

        @Test
        void sync_shouldTouchNoOtherPagesItems_inAPageScopedRun() {
            pageReads("111", page("111", "Home", 3, "<p>Scoped.</p>", HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash", pointId("p-111")));
            fingerprints.save(SCOPE, "page:222", pageFingerprint(4, "hash", pointId("p-222")));
            fingerprints.save(SCOPE, "page:333", pageFingerprint(1, "hash", pointId("p-333")));

            var result = sync(PAGE_111);

            assertThat(result.status()).isEqualTo(SyncStatus.COMPLETED);
            verify(index, never()).deleteByFilter(anyString(), any());
            assertThat(storedFingerprints()).containsKeys("page:222", "page:333");
        }

        @Test
        void sync_shouldReportErrorsDeleteNothingAndSaveNoCursor_whenThePageListingFails() {
            confluence.stubFor(get(urlPathEqualTo(SPACE_PAGES)).willReturn(badRequest()));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash", pointId("p-111")));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 0));
            verify(index, never()).deleteByFilter(anyString(), any());
            assertThat(storedFingerprints()).containsKey("page:111");
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
        }

        @Test
        void sync_shouldKeepTheOtherPagesAttachments_butDeleteNothing_whenOneAttachmentListingFails() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"), page("222", "Other", 1, null, "/spaces/DEV/pages/222", "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 10L, "text/plain"));
            confluence.stubFor(get(urlPathEqualTo(pagePath("222/attachments"))).willReturn(badRequest()));
            downloadServes("guide.md", "guide text");
            fingerprints.save(SCOPE, "attachment:att-8", withPageId(attachmentFingerprint("att-8", "other.md", 1, "hash",
                    pointId("p-att-8")), "222"));

            var logged = syncLogging(ATTACHMENTS_ONLY);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 1));
            assertThat(logged.messages()).contains("Listing attachments of page 222 failed; the run will delete nothing.");
            assertThat(upsertedParts()).extracting(Part::attachmentId).containsOnly("att-1");
            assertThat(storedFingerprints()).containsKey("attachment:att-8");
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
        }

        @Test
        void sync_shouldFail_whenConfluenceHasNoSpaceWithTheKey() {
            confluence.stubFor(get(urlPathEqualTo("/wiki/api/v2/spaces")).withQueryParam("keys", equalTo("DEV"))
                    .willReturn(okJson("{\"results\": []}")));

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(NoSuchElementException.class)
                    .hasMessage("No Confluence space found for key 'DEV'.");
        }

        @Test
        void sync_shouldExpectTheAttachmentsThePatternFinds_keepAnExistingOneItHides_andRemoveAMissingOne() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("present", "notes.md", 1, 10L, "text/plain"),
                    attachment("wanted", "Wanted-spec.md", 1, 10L, "text/plain"));
            downloadServes("Wanted-spec.md", "spec");
            fingerprints.save(SCOPE, "attachment:present", attachmentFingerprint("present", "notes.md", 1, "hash", pointId("keep")));
            fingerprints.save(SCOPE, "attachment:gone", attachmentFingerprint("gone", "gone.md", 1, "hash", pointId("delete")));

            var result = sync(new ConfluenceSyncRequest("DEV", null, "wanted", true));

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 2));
            assertThat(removals()).containsExactly(removal(pointId("delete")));
            assertThat(storedFingerprints()).containsOnlyKeys("attachment:present", "attachment:wanted");
            confluence.verify(0, getRequestedFor(urlEqualTo("/wiki/download/notes.md")));
        }

        @Test
        void sync_shouldListTheAttachmentsOfAtMostFourPagesAtATime_inTheLogContextOfTheRun() throws Exception {
            var client = clientListing(6);
            var inFlight = new AtomicInteger();
            var maxInFlight = new AtomicInteger();
            var fourEntered = new CountDownLatch(4);
            var allEntered = new CountDownLatch(6);
            var release = new CountDownLatch(1);
            var logContexts = new ArrayList<String>();
            when(client.pageAttachments(anyString())).thenAnswer(call -> {
                maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                synchronized (logContexts) {
                    logContexts.add(MDC.get("scope"));
                }
                fourEntered.countDown();
                allEntered.countDown();
                release.await(5, TimeUnit.SECONDS);
                inFlight.decrementAndGet();
                return List.of();
            });

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var run = executor.submit(() -> {
                    MDC.put("scope", "confluence:DEV");
                    return syncWith(client, ATTACHMENTS_ONLY);
                });
                assertThat(fourEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(allEntered.await(200, TimeUnit.MILLISECONDS)).isFalse();
                release.countDown();

                assertThat(run.get(5, TimeUnit.SECONDS)).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            }
            assertThat(maxInFlight).hasValue(ConfluenceSync.ATTACHMENT_LISTING_CONCURRENCY);
            assertThat(logContexts).hasSize(6).containsOnly("confluence:DEV");
        }

        @Test
        void sync_shouldRethrowAnErrorOfAnAttachmentListingUnchanged() {
            var client = clientListing(2);
            var error = new OutOfMemoryError("listing");
            when(client.pageAttachments(anyString())).thenReturn(List.of());
            when(client.pageAttachments("2")).thenThrow(error);

            assertThatThrownBy(() -> syncWith(client, ATTACHMENTS_ONLY)).isSameAs(error);
            assertThat(storedFingerprints()).isEmpty();
        }

        @Test
        void sync_shouldStopListing_andKeepTheInterrupt_whenTheRunIsInterruptedWhileThePagesWaitForTheirListing() throws Exception {
            var client = clientListing(5);
            var fourEntered = new CountDownLatch(4);
            var neverReleased = new CountDownLatch(1);
            when(client.pageAttachments(anyString())).thenAnswer(call -> {
                fourEntered.countDown();
                try {
                    neverReleased.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("The listing was interrupted", e);
                }
                return List.of();
            });
            var failure = new AtomicReference<Throwable>();
            var interrupted = new AtomicReference<Boolean>();
            var finished = new CountDownLatch(1);

            var messages = loggedMessagesOf("org.quaia.rag.sync", () -> {
                try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    var run = executor.submit(() -> {
                        failure.set(catchThrowable(() -> syncWith(client, ATTACHMENTS_ONLY)));
                        interrupted.set(Thread.currentThread().isInterrupted());
                        finished.countDown();
                    });
                    assertThat(awaitUninterruptibly(fourEntered, 5, TimeUnit.SECONDS)).isTrue();
                    run.cancel(true);
                    assertThat(awaitUninterruptibly(finished, 5, TimeUnit.SECONDS)).isTrue();
                }
            });

            assertThat(failure.get()).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Interrupted while waiting for 5 run(s) of the task");
            assertThat(interrupted.get()).isTrue();
            assertThat(messages).noneMatch(message -> message.startsWith("Listing attachments of page"));
            verify(index, never()).upsert(anyString(), anyList());
        }

        @Test
        void sync_shouldThrowTheCancellation_withoutLoggingAFailedListing_whenTheRunIsInterruptedWhileThePagesAreListed() {
            var client = clientListing(1);
            var interruption = new IllegalStateException("The listing was interrupted");
            when(client.pagesInSpace("555")).thenAnswer(call -> {
                Thread.currentThread().interrupt();
                throw interruption;
            });
            var failure = new AtomicReference<Throwable>();

            var messages = loggedMessagesOf("org.quaia.rag.sync", () -> failure.set(catchThrowable(() -> syncWith(client, SPACE))));

            assertThat(Thread.interrupted()).isTrue();
            assertThat(failure.get()).isInstanceOf(CancellationException.class).hasCause(interruption)
                    .hasMessage("Listing the pages of space DEV was cancelled.");
            assertThat(messages).noneMatch(message -> message.startsWith("Listing pages for space"));
            verify(client, never()).pageAttachments(anyString());
        }
    }

    @Nested
    class Reconciliation {

        @Test
        void sync_shouldDeleteOnlyThisSpacesPointsAndTheFingerprintOfARemovedPage_andCountTheRemoval() {
            spaceHasPages();
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash", pointId("p1"), pointId("p2")));

            var logged = syncLogging(SPACE);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            assertThat(removals()).containsExactly(removal(pointId("p1"), pointId("p2")));
            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints()).isEmpty();
            assertThat(logged.messages()).contains("Item page:111 of scope confluence:DEV no longer exists; scheduling removal.",
                    "Deleted removed item page:111 of scope confluence:DEV (2 point(s)).");
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).contains(new SyncCursor("2026-11-16T08:00:30Z", 1));
        }

        @Test
        void sync_shouldDeleteTheFingerprintOnly_ofARemovedItemWithoutPoints() {
            spaceHasPages();
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash"));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            verify(index, never()).deleteByFilter(anyString(), any());
            assertThat(storedFingerprints()).isEmpty();
        }

        @Test
        void sync_shouldResetTheSpacesFingerprintsAndIngestItsUnchangedPageAgain_whenItsPointsAreGone() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 3, HELLO, HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash(HELLO, "Home"), pointId("a")));
            when(index.hasPoints(anyString(), any())).thenReturn(false);

            var logged = syncLogging(SPACE);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            var spaceFilter = new VectorFilter(List.of(new FieldCondition("spaceKey", new MatchValue("DEV"))), List.of());
            verify(index).hasPoints(COLLECTION, spaceFilter);
            assertThat(logged.messages()).contains("Stored points of confluence:DEV are missing; resetting its 1 fingerprint(s).");
            assertThat(upsertedParts()).hasSize(1);
            assertThat(storedFingerprints().get("page:111").pointIds()).containsExactly(upsertedParts().getFirst().pointId());
        }

        @Test
        void sync_shouldNeverAskForTheSpacesPoints_whenNoFingerprintNamesAny() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash(HELLO, "Home")));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            verify(index, never()).hasPoints(anyString(), any());
            assertThat(storedFingerprints()).containsKey("page:111");
        }

        @Test
        void sync_shouldFailTheRun_beforeAnyItem_whenARemovalFails() {
            spaceHasPages(page("222", "Other", 1, null, "/spaces/DEV/pages/222", "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash", pointId("p-111")));
            var failure = new IllegalStateException("Qdrant refused the deletion");
            doThrow(failure).when(index).deleteByFilter(anyString(), any());

            assertThatThrownBy(() -> sync(SPACE)).isSameAs(failure);

            assertThat(storedFingerprints()).containsOnlyKeys("page:111");
            confluence.verify(0, getRequestedFor(urlPathEqualTo(pagePath("222"))));
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
        }
    }

    @Nested
    class Items {

        @Test
        void sync_shouldCountAFailedItem_keepItsFingerprint_andSaveNoCursor_butSyncTheOtherItems() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"), page("222", "Other", 1, null, "/spaces/DEV/pages/222", "555"));
            confluence.stubFor(get(urlPathEqualTo(pagePath("111"))).willReturn(badRequest()));
            pageReads("222", page("222", "Other", 1, HELLO, "/spaces/DEV/pages/222", "555"));

            var logged = syncLogging(SPACE);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 1));
            assertThat(storedFingerprints()).containsOnlyKeys("page:222");
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
            assertThat(logged.messages()).anyMatch(message -> message.startsWith("Failed to sync Confluence item page:111 in DEV: "))
                    .contains("Confluence sync of confluence:DEV finished (completed_with_errors): 1 processed, 0 skipped, 1 failed.");
        }

        @Test
        void sync_shouldCountASkippedItem_withoutAFailure_andSaveTheCursor() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "archive.zip", 1, 10L, "application/zip"));
            when(extractor.skipReason("archive.zip"))
                    .thenReturn(Optional.of(new SkipReason("attachments of type 'zip' are not ingested", false)));

            var logged = syncLogging(ATTACHMENTS_ONLY);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            assertThat(logged.messages()).contains(
                    "Skipping Confluence item attachment:att-1 in DEV: attachments of type 'zip' are not ingested",
                    "Confluence sync of confluence:DEV finished (completed): 0 processed, 1 skipped, 0 failed.");
            assertThat(storedFingerprints()).isEmpty();
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).contains(new SyncCursor("2026-11-16T08:00:30Z", 0));
        }

        @Test
        void sync_shouldSaveTheCursorWithTheRunStartAndNoItems_whenTheSpaceIsEmpty() {
            spaceHasPages();

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).contains(new SyncCursor("2026-11-16T08:00:30Z", 0));
        }

        @Test
        void sync_shouldThrowTheCancellation_withoutCountingAFailure_whenTheRunIsInterruptedDuringAnItem() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 10L, "text/plain"));
            downloadServes("guide.md", "guide text");
            var interruption = new IllegalStateException("The conversion was interrupted");
            doAnswer(call -> {
                Thread.currentThread().interrupt();
                throw interruption;
            }).when(extractor).extract(anyString(), any());

            var failure = catchThrowable(() -> sync(ATTACHMENTS_ONLY));

            assertThat(Thread.interrupted()).isTrue();
            assertThat(failure).isInstanceOf(CancellationException.class).hasCause(interruption);
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
        }

        @Test
        void sync_shouldRethrowAnErrorOfAnItemUnchanged() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 10L, "text/plain"));
            downloadServes("guide.md", "guide text");
            var error = new StackOverflowError("deep");
            doThrow(error).when(extractor).extract(anyString(), any());

            assertThatThrownBy(() -> sync(ATTACHMENTS_ONLY)).isSameAs(error);
            assertThat(storedFingerprints()).isEmpty();
        }
    }

    @Nested
    class PageBodies {

        @Test
        void sync_shouldIngestANewPage_withItsChunksAsParts_thenSaveItsFingerprint_andTheCursor() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 3, "<h2>S</h2><p>Alpha text.</p>", HOME_LINK, "555"));

            var logged = syncLogging(SPACE);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            var parts = upsertedParts();
            assertThat(parts).containsExactly(new Part(DocumentSource.CONFLUENCE, "DEV", "111", "Home", null, null, null,
                    "%s/wiki/spaces/DEV/pages/111".formatted(confluence.baseUrl()), null, null, null, PAGE_BODY, "Home", "Home > S",
                    "Home > S\n\nAlpha text.", null, null, 0, null));
            var order = inOrder(index, metadata.mock);
            order.verify(index).upsert(eq(COLLECTION), anyList());
            order.verify(metadata.mock).write(eq(recordId("page:111")), any());
            assertThat(storedFingerprints().get("page:111")).isEqualTo(new ConfluenceFingerprint(3,
                    pageHash("<h2>S</h2><p>Alpha text.</p>", "Home"), 3, "111", "Home", HOME_LINK, null, null, null, "page_body",
                    List.of(parts.getFirst().pointId())));
            assertThat(storedRecord("page:111").fieldNames()).toIterable().containsExactly("kind", "scope", "itemKey", "version",
                    "contentHash", "schemaVersion", "pageId", "title", "webui", "itemKind", "pointIds");
            assertThat(logged.messages()).contains("Ingested 1 chunk(s) of page:111 in space DEV.");
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).contains(new SyncCursor("2026-11-16T08:00:30Z", 1));
        }

        @Test
        void sync_shouldSkipAnUnchangedPageWithoutFetchingIt_whenItsFingerprintHoldsTheStoredPayloadFields() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            var storedPointId = UUID.randomUUID().toString();
            metadata.store(recordId("page:111"), Map.ofEntries(entry("kind", "sync-fingerprint"), entry("scope", "confluence:DEV"),
                    entry("itemKey", "page:111"), entry("version", 3), entry("contentHash", pageHash(HELLO, "Home")),
                    entry("schemaVersion", 3), entry("pageId", "111"), entry("title", "Home"), entry("webui", HOME_LINK),
                    entry("itemKind", "page_body"), entry("pointIds", List.of(storedPointId))));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            confluence.verify(0, getRequestedFor(urlPathEqualTo(pagePath("111"))));
            verify(index, never()).upsert(anyString(), anyList());
            verify(metadata.mock, never()).write(startsWith(RECORD_PREFIX), any());
        }

        @Test
        void sync_shouldUpdateTheStoredLinkWithoutEmbedding_whenOnlyThePagesLinkChanged() {
            var newLink = "/spaces/DEV/pages/111/Home";
            spaceHasPages(page("111", "Home", 3, null, newLink, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash(HELLO, "Home"), pointId("pt-1")));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            verify(index).setPayload(COLLECTION, Map.of("pageUrl", "%s/wiki%s".formatted(confluence.baseUrl(), newLink)),
                    List.of(pointId("pt-1")));
            assertThat(storedFingerprints().get("page:111").webui()).isEqualTo(newLink);
            confluence.verify(0, getRequestedFor(urlPathEqualTo(pagePath("111"))));
            verify(index, never()).upsert(anyString(), anyList());
        }

        @Test
        void sync_shouldLeaveEveryPageBodyUntouched_whenPageBodiesAreSkipped() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));

            var result = sync(ATTACHMENTS_ONLY);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            confluence.verify(0, getRequestedFor(urlPathEqualTo(pagePath("111"))));
            assertThat(storedFingerprints()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"<p>Hello <a>link</a>.</p>", "<p>Hello <a ri:version-at-save=\"1\">link</a>.</p>"})
        void sync_shouldKeepTheStoredPoints_andSaveTheNewVersion_whenANewVersionHasTheSameText(String newBody) {
            spaceHasPages(page("111", "Home", 4, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 4, newBody, HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash("<p>Hello <a>link</a>.</p>", "Home"), pointId("a")));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            verify(index, never()).upsert(anyString(), anyList());
            verify(index, never()).deleteByIds(anyString(), anyList());
            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
            var stored = storedFingerprints().get("page:111");
            assertThat(stored.version()).isEqualTo(4);
            assertThat(stored.pointIds()).containsExactly(pointId("a"));
        }

        @Test
        void sync_shouldUpdateTheStoredLink_andCountThePage_whenANewVersionHasTheSameTextAndANewLink() {
            var newLink = "/spaces/DEV/pages/111/Home";
            spaceHasPages(page("111", "Home", 4, null, newLink, "555"));
            pageReads("111", page("111", "Home", 4, HELLO, newLink, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash(HELLO, "Home"), pointId("a")));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            verify(index).setPayload(COLLECTION, Map.of("pageUrl", "%s/wiki%s".formatted(confluence.baseUrl(), newLink)),
                    List.of(pointId("a")));
            assertThat(storedFingerprints().get("page:111")).extracting(ConfluenceFingerprint::version, ConfluenceFingerprint::webui)
                    .containsExactly(4, newLink);
        }

        @Test
        void sync_shouldIngestARenamedPageAgain_underItsNewTitle_whenItsVersionIsUnchanged() {
            spaceHasPages(page("111", "Renamed Home", 3, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Renamed Home", 3, "<h2>S</h2><p>Hello.</p>", HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash(HELLO, "Home"), pointId("stale-1")));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            var part = upsertedParts().getFirst();
            assertThat(part.breadcrumb()).isEqualTo("Renamed Home > S");
            assertThat(part.text()).startsWith("Renamed Home > S");
            assertThat(part.pageTitle()).isEqualTo("Renamed Home");
            assertThat(part.documentName()).isEqualTo("Renamed Home");
            verify(index).deleteByIds(COLLECTION, List.of(pointId("stale-1")));
        }

        @Test
        void sync_shouldUpsertTheNewParts_thenDeleteThePreviousPointsNotAmongThem_thenSaveTheFingerprint_whenThePageChanged() {
            spaceHasPages(page("111", "Home", 6, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 6, "<p>New content.</p>", HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "old", pointId("old-1"), pointId("old-2")));

            sync(SPACE);

            var order = inOrder(index, metadata.mock);
            order.verify(index).upsert(eq(COLLECTION), anyList());
            order.verify(index).deleteByIds(COLLECTION, List.of(pointId("old-1"), pointId("old-2")));
            order.verify(metadata.mock).write(eq(recordId("page:111")), any());
            assertThat(storedFingerprints().get("page:111").pointIds()).containsExactly(upsertedParts().getFirst().pointId());
        }

        @Test
        void sync_shouldDeleteTheStoredPoints_andStoreNone_whenTheChangedPageHasNoText() {
            spaceHasPages(page("111", "Home", 6, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 6, "", HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "old", pointId("old-1")));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            verify(index, never()).upsert(anyString(), anyList());
            verify(index).deleteByIds(COLLECTION, List.of(pointId("old-1")));
            assertThat(storedFingerprints().get("page:111").pointIds()).isEmpty();
        }

        @Test
        void sync_shouldSkipThePageWithoutAFailure_whenItDisappearsBeforeItsBodyIsFetched() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            confluence.stubFor(get(urlPathEqualTo(pagePath("111"))).willReturn(notFound()));

            var logged = syncLogging(SPACE);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            assertThat(logged.messages()).contains("Page page:111 disappeared before its body was fetched; skipping.");
            assertThat(storedFingerprints()).isEmpty();
        }

        @Test
        void sync_shouldIngestAnUnchangedPageAgain_whenItsFingerprintHasAnotherIngestionSchema() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 3, HELLO, HOME_LINK, "555"));
            var previousSchemaHash = ContentHash.of(PageMarkdown.render(HELLO, "Home"), "2");
            fingerprints.save(SCOPE, "page:111", withSchemaVersion(pageFingerprint(3, previousSchemaHash, pointId("a")), 2));

            var result = sync(SPACE);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            confluence.verify(1, getRequestedFor(urlPathEqualTo(pagePath("111"))));
            assertThat(upsertedParts()).hasSize(1);
            assertThat(storedFingerprints().get("page:111").schemaVersion()).isEqualTo(3);
        }

        @Test
        void sync_shouldStoreNoPageUrl_whenThePageHasNoListedLink() {
            spaceHasPages(page("111", "Home", 3, null, null, "555"));
            pageReads("111", page("111", "Home", 3, HELLO, null, "555"));

            sync(SPACE);

            assertThat(upsertedParts()).singleElement().extracting(Part::pageUrl).isNull();
            assertThat(storedFingerprints().get("page:111").webui()).isNull();
        }
    }

    @Nested
    class Attachments {

        @Test
        void sync_shouldDownloadExtractAndStoreANewAttachment_andSaveItsFingerprintLast() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 11L, "text/plain"));
            downloadServes("guide.md", "guide text");

            var logged = syncLogging(ATTACHMENTS_ONLY);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            confluence.verify(1, getRequestedFor(urlEqualTo("/wiki/download/guide.md")));
            var parts = upsertedParts();
            assertThat(parts).singleElement().satisfies(part -> {
                assertThat(part.breadcrumb()).isEqualTo("Home > guide.md > page 1 of 1");
                assertThat(part.text()).endsWith("guide text");
                assertThat(part.documentName()).isEqualTo("guide.md");
            });
            assertThat(storedFingerprints().get("attachment:att-1")).isEqualTo(new ConfluenceFingerprint(1,
                    ContentHash.of("guide text".getBytes(UTF_8), "3", "Home", "guide.md"), 3, "111", "Home", HOME_LINK, "att-1", "guide.md",
                    "text/plain", "attachment", List.of(parts.getFirst().pointId())));
            var order = inOrder(index, metadata.mock);
            order.verify(index).upsert(eq(COLLECTION), anyList());
            order.verify(metadata.mock).write(eq(recordId("attachment:att-1")), any());
            assertThat(logged.messages()).contains("Ingested 1 part(s) of attachment:att-1 in space DEV.");
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isPresent();
        }

        @Test
        void sync_shouldSkipAnUnchangedAttachmentWithoutDownloadingIt() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 5L, "text/plain"));
            fingerprints.save(SCOPE, "attachment:att-1", attachmentFingerprint("att-1", "guide.md", 1, "hash", pointId("point-1")));

            var result = sync(ATTACHMENTS_ONLY);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            confluence.verify(0, getRequestedFor(urlEqualTo("/wiki/download/guide.md")));
            verify(index, never()).upsert(anyString(), anyList());
            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
        }

        @Test
        void sync_shouldDownloadAnUnchangedAttachmentAgain_whenItsFingerprintHasAnotherIngestionSchema() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 10L, "text/plain"));
            downloadServes("guide.md", "guide text");
            var previousSchemaHash = ContentHash.of("guide text".getBytes(UTF_8), "2", "Home", "guide.md");
            fingerprints.save(SCOPE, "attachment:att-1", withSchemaVersion(attachmentFingerprint("att-1", "guide.md", 1,
                    previousSchemaHash, pointId("point-1")), 2));

            var result = sync(ATTACHMENTS_ONLY);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            confluence.verify(1, getRequestedFor(urlEqualTo("/wiki/download/guide.md")));
            assertThat(upsertedParts()).hasSize(1);
            verify(index).deleteByIds(COLLECTION, List.of(pointId("point-1")));
        }

        @ParameterizedTest
        @CsvSource({"Renamed Home, guide.md, Renamed Home > guide.md > page 1 of 1", "Home, renamed.md, Home > renamed.md > page 1 of 1"})
        void sync_shouldIngestTheAttachmentAgain_whenItOrItsPageWasRenamed(String pageTitle, String attachmentName, String breadcrumb) {
            spaceHasPages(page("111", pageTitle, 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", attachmentName, 1, 5L, "text/plain"));
            downloadServes(attachmentName, "guide text");
            fingerprints.save(SCOPE, "attachment:att-1", attachmentFingerprint("att-1", "guide.md", 1, "hash", pointId("point-1")));

            var result = sync(ATTACHMENTS_ONLY);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            var part = upsertedParts().getFirst();
            assertThat(part.breadcrumb()).isEqualTo(breadcrumb);
            assertThat(part.text()).startsWith(breadcrumb);
            assertThat(part.attachmentName()).isEqualTo(attachmentName);
            assertThat(part.documentName()).isEqualTo(attachmentName);
        }

        @ParameterizedTest
        @CsvSource({"/spaces/DEV/pages/111/Home, text/plain, 111", "/spaces/DEV/pages/111, text/markdown, 111",
                "/spaces/DEV/pages/111, text/plain, 112"})
        void sync_shouldUpdateTheStoredMetadataWithoutDownloading_whenTheLinkMediaTypeOrPageOfAnUnchangedAttachmentChanged(String link,
                                                                                                                  String mediaType,
                                                                                                                  String pageId) {
            spaceHasPages(page(pageId, "Home", 3, null, link, "555"));
            pageHasAttachments(pageId, attachment("att-1", "guide.md", 1, 5L, mediaType));
            fingerprints.save(SCOPE, "attachment:att-1", attachmentFingerprint("att-1", "guide.md", 1, "hash", pointId("point-1")));

            var logged = syncLogging(ATTACHMENTS_ONLY);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            confluence.verify(0, getRequestedFor(urlEqualTo("/wiki/download/guide.md")));
            var fields = new LinkedHashMap<String, Object>();
            fields.put("pageId", pageId);
            fields.put("pageUrl", "%s/wiki%s".formatted(confluence.baseUrl(), link));
            fields.put("mediaType", mediaType);
            verify(index).setPayload(COLLECTION, fields, List.of(pointId("point-1")));
            assertThat(storedFingerprints().get("attachment:att-1")).isEqualTo(new ConfluenceFingerprint(1, "hash", 3, pageId, "Home",
                    link, "att-1", "guide.md", mediaType, "attachment", List.of(pointId("point-1"))));
            assertThat(logged.messages()).contains("Updated metadata of attachment:att-1 in confluence:DEV without re-embedding.");
        }

        @Test
        void sync_shouldKeepTheStoredPointsWithoutCountingTheAttachment_whenANewVersionHasTheSameContent() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 2, 10L, "text/plain"));
            downloadServes("guide.md", "guide text");
            var sameHash = ContentHash.of("guide text".getBytes(UTF_8), "3", "Home", "guide.md");
            fingerprints.save(SCOPE, "attachment:att-1", attachmentFingerprint("att-1", "guide.md", 1, sameHash, pointId("point-1")));

            var result = sync(ATTACHMENTS_ONLY);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            verify(index, never()).upsert(anyString(), anyList());
            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
            assertThat(storedFingerprints().get("attachment:att-1")).extracting(ConfluenceFingerprint::version,
                    ConfluenceFingerprint::pointIds).containsExactly(2, List.of(pointId("point-1")));
        }

        @Test
        void sync_shouldUpdateTheStoredMetadata_andCountTheAttachment_whenANewVersionHasTheSameContentAndANewMediaType() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 2, 10L, "text/markdown"));
            downloadServes("guide.md", "guide text");
            var sameHash = ContentHash.of("guide text".getBytes(UTF_8), "3", "Home", "guide.md");
            fingerprints.save(SCOPE, "attachment:att-1", attachmentFingerprint("att-1", "guide.md", 1, sameHash, pointId("point-1")));

            var result = sync(ATTACHMENTS_ONLY);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 1));
            var fields = Map.of("pageId", "111", "pageUrl", "%s/wiki%s".formatted(confluence.baseUrl(), HOME_LINK), "mediaType",
                    "text/markdown");
            verify(index).setPayload(COLLECTION, fields, List.of(pointId("point-1")));
            verify(index, never()).upsert(anyString(), anyList());
        }

        @ParameterizedTest
        @CsvSource({"guide.md, 11, 10", "archive.zip, 5, 100"})
        void sync_shouldSkipAnAttachmentBeforeItsDownload_whenItsTypeOrListedSizeRulesItOut(String name, long fileSize, long maxBytes) {
            environment.put("RAG_MAX_ATTACHMENT_BYTES", String.valueOf(maxBytes));
            when(extractor.skipReason("archive.zip"))
                    .thenReturn(Optional.of(new SkipReason("attachments of type 'zip' are not ingested", false)));
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", name, 1, fileSize, "application/octet-stream"));

            var result = sync(ATTACHMENTS_ONLY);

            assertThat(result).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            confluence.verify(0, getRequestedFor(urlEqualTo("/wiki/download/%s".formatted(name))));
            verify(index, never()).upsert(anyString(), anyList());
            assertThat(storedFingerprints()).isEmpty();
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isPresent();
        }

        @Test
        void sync_shouldSkipAnAttachmentWithoutAFailure_whenOnlyItsDownloadRevealsItIsTooLarge() {
            environment.put("RAG_MAX_ATTACHMENT_BYTES", "10");
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 0L, "text/plain"));
            downloadServes("guide.md", "x".repeat(99));

            var logged = syncLogging(ATTACHMENTS_ONLY);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED, 0));
            assertThat(logged.messages()).contains(
                    "Skipping Confluence item attachment:att-1 in DEV: it is 11 bytes once downloaded, exceeding the 10-byte limit");
            verify(index, never()).upsert(anyString(), anyList());
            assertThat(storedFingerprints()).isEmpty();
            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isPresent();
        }

        @Test
        void sync_shouldFailTheAttachment_whenItHasNoDownloadLink() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", "{\"id\": \"att-1\", \"title\": \"guide.md\", \"version\": {\"number\": 1}, \"fileSize\": 5}");

            var logged = syncLogging(ATTACHMENTS_ONLY);

            assertThat(logged.result()).isEqualTo(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 0));
            assertThat(logged.messages())
                    .contains("Failed to sync Confluence item attachment:att-1 in DEV: Attachment att-1 has no download link.");
        }
    }

    @Nested
    class LockChecks {

        @Test
        void sync_shouldStopBeforeTheNextItem_whenTheLockIsTakenOverAfterAnItemsLastWrite() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"), page("222", "Other", 1, null, "/spaces/DEV/pages/222", "555"));
            pageReads("111", page("111", "Home", 3, HELLO, HOME_LINK, "555"));
            takeOverWhenWritten(recordId("page:111"));

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(LockLostException.class)
                    .hasMessage("Lock for scope confluence:DEV was taken over; this run stops without further writes.");

            confluence.verify(0, getRequestedFor(urlPathEqualTo(pagePath("222"))));
        }

        @Test
        void sync_shouldSaveNoCursor_whenTheLockIsTakenOverAfterTheLastItem() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 3, HELLO, HOME_LINK, "555"));
            takeOverWhenWritten(recordId("page:111"));

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(LockLostException.class);

            assertThat(cursors.cursor(SCOPE, SyncCursor.class)).isEmpty();
        }

        @Test
        void sync_shouldUpsertNothing_whenTheLockIsTakenOverWhileTheAttachmentIsExtracted() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 1, 10L, "text/plain"));
            downloadServes("guide.md", "guide text");
            doAnswer(call -> {
                locks.takeOver();
                return singlePage("guide text");
            }).when(extractor).extract(anyString(), any());

            assertThatThrownBy(() -> sync(ATTACHMENTS_ONLY)).isInstanceOf(LockLostException.class);

            verify(index, never()).upsert(anyString(), anyList());
            assertThat(storedFingerprints()).isEmpty();
        }

        @Test
        void sync_shouldDeleteNoPreviousPoint_whenTheLockIsTakenOverDuringTheUpsert() {
            spaceHasPages(page("111", "Home", 6, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 6, "<p>New content.</p>", HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "old", pointId("old-1")));
            doAnswer(call -> locks.takeOver()).when(index).upsert(anyString(), anyList());

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(LockLostException.class);

            verify(index, never()).deleteByIds(anyString(), anyList());
            assertThat(storedFingerprints().get("page:111").contentHash()).isEqualTo("old");
        }

        @Test
        void sync_shouldSaveNoFingerprint_whenTheLockIsTakenOverWhileThePreviousPointsAreDeleted() {
            spaceHasPages(page("111", "Home", 6, null, HOME_LINK, "555"));
            pageReads("111", page("111", "Home", 6, "<p>New content.</p>", HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "old", pointId("old-1")));
            doAnswer(call -> locks.takeOver()).when(index).deleteByIds(anyString(), anyList());

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(LockLostException.class);

            assertThat(storedFingerprints().get("page:111").contentHash()).isEqualTo("old");
        }

        @Test
        void sync_shouldSetNoPayload_whenTheLockIsTakenOverBeforeTheMetadataOfAnAttachmentWithTheSameContentIsUpdated() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            pageHasAttachments("111", attachment("att-1", "guide.md", 2, 10L, "text/markdown"));
            downloadServes("guide.md", "guide text");
            var sameHash = ContentHash.of("guide text".getBytes(UTF_8), "3", "Home", "guide.md");
            fingerprints.save(SCOPE, "attachment:att-1", attachmentFingerprint("att-1", "guide.md", 1, sameHash, pointId("point-1")));
            when(extractor.skipReason("guide.md")).thenAnswer(call -> {
                locks.takeOver();
                return Optional.empty();
            });

            assertThatThrownBy(() -> sync(ATTACHMENTS_ONLY)).isInstanceOf(LockLostException.class);

            verify(index, never()).setPayload(anyString(), anyMap(), anyList());
        }

        @Test
        void sync_shouldRewriteNoFingerprint_whenTheLockIsTakenOverWhileThePayloadIsUpdated() {
            spaceHasPages(page("111", "Home", 3, null, "/spaces/DEV/pages/111/Home", "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash(HELLO, "Home"), pointId("pt-1")));
            doAnswer(call -> locks.takeOver()).when(index).setPayload(anyString(), anyMap(), anyList());

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(LockLostException.class);

            assertThat(storedFingerprints().get("page:111").webui()).isEqualTo(HOME_LINK);
        }

        @Test
        void sync_shouldRemoveNoFurtherItem_whenTheLockIsTakenOverWhileAnItemIsRemoved() {
            spaceHasPages();
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, "hash", pointId("p-111")));
            fingerprints.save(SCOPE, "page:222", pageFingerprint(3, "hash", pointId("p-222")));
            doAnswer(call -> locks.takeOver()).when(index).deleteByFilter(anyString(), any());

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(LockLostException.class);

            assertThat(removals()).containsExactly(removal(pointId("p-111")));
            assertThat(storedFingerprints()).containsOnlyKeys("page:222");
        }

        @Test
        void sync_shouldResetNoFingerprint_whenTheLockIsTakenOverWhileThePointsOfTheSpaceAreChecked() {
            spaceHasPages(page("111", "Home", 3, null, HOME_LINK, "555"));
            fingerprints.save(SCOPE, "page:111", pageFingerprint(3, pageHash(HELLO, "Home"), pointId("a")));
            when(index.hasPoints(anyString(), any())).thenAnswer(call -> {
                locks.takeOver();
                return false;
            });

            assertThatThrownBy(() -> sync(SPACE)).isInstanceOf(LockLostException.class);

            assertThat(storedFingerprints()).containsKey("page:111");
        }
    }

    private record Logged(SyncResult result, List<String> messages) {
    }

    private SyncResult sync(ConfluenceSyncRequest request) {
        var config = new RagSyncConfig(environment(environment));
        return syncWithClients(config, () -> new ConfluenceClient(config.confluence()), request);
    }

    private SyncResult syncWith(ConfluenceClient client, ConfluenceSyncRequest request) {
        return syncWithClients(new RagSyncConfig(environment(environment)), () -> client, request);
    }

    private SyncResult syncWithClients(RagSyncConfig config, Provider<ConfluenceClient> clients, ConfluenceSyncRequest request) {
        var sync = new ConfluenceSync(config, () -> index, () -> metadata.mock, extractor, budgetManager, CLOCK, clients);
        return sync.sync(request, lock);
    }

    private Logged syncLogging(ConfluenceSyncRequest request) {
        var result = new AtomicReference<SyncResult>();
        var messages = loggedMessagesOf("org.quaia.rag.sync", () -> result.set(sync(request)));
        return new Logged(result.get(), messages);
    }

    private ConfluenceClient clientListing(int pageCount) {
        var client = mock(ConfluenceClient.class);
        when(client.spaceId("DEV")).thenReturn("555");
        var pages = IntStream.rangeClosed(1, pageCount)
                .mapToObj(id -> new ConfluencePage(String.valueOf(id), "Page %d".formatted(id), "555", 1, null, null))
                .toList();
        when(client.pagesInSpace("555")).thenReturn(pages);
        return client;
    }

    private void takeOverWhenWritten(String recordId) {
        doAnswer(call -> {
            metadata.records.put(call.getArgument(0), JSON.valueToTree(call.getArgument(1)));
            if (recordId.equals(call.getArgument(0))) {
                locks.takeOver();
            }
            return null;
        }).when(metadata.mock).write(anyString(), any());
    }

    private void spaceHasPages(String... pages) {
        confluence.stubFor(get(urlPathEqualTo(SPACE_PAGES)).willReturn(okJson("{\"results\": [%s]}".formatted(String.join(", ", pages)))));
    }

    private void pageReads(String pageId, String page) {
        confluence.stubFor(get(urlPathEqualTo(pagePath(pageId))).withQueryParam("body-format", equalTo("storage"))
                .willReturn(okJson(page)));
    }

    private void pageHasAttachments(String pageId, String... attachments) {
        confluence.stubFor(get(urlPathEqualTo(pagePath("%s/attachments".formatted(pageId))))
                .willReturn(okJson("{\"results\": [%s]}".formatted(String.join(", ", attachments)))));
    }

    private void downloadServes(String name, String content) {
        confluence.stubFor(get(urlEqualTo("/wiki/download/%s".formatted(name))).willReturn(ok().withBody(content.getBytes(UTF_8))));
    }

    private static String pagePath(String pageIdAndRest) {
        return "%s%s".formatted(PAGE, pageIdAndRest);
    }

    private static String recordId(String itemKey) {
        return "%s%s".formatted(RECORD_PREFIX, itemKey);
    }

    private static String page(String id, String title, int version, @Nullable String body, @Nullable String webui,
                               String spaceId) {
        var page = new LinkedHashMap<String, Object>();
        page.put("id", id);
        page.put("title", title);
        page.put("spaceId", spaceId);
        page.put("version", Map.of("number", version));
        page.put("_links", webui == null ? Map.of() : Map.of("webui", webui));
        if (body != null) {
            page.put("body", Map.of("storage", Map.of("value", body, "representation", "storage")));
        }
        return toJson(page);
    }

    private static String attachment(String id, String title, int version, long fileSize, String mediaType) {
        return toJson(Map.of("id", id, "title", title, "version", Map.of("number", version), "fileSize", fileSize, "mediaType", mediaType,
                "downloadLink", "/download/%s".formatted(title)));
    }

    private static ExtractedDocument singlePage(String text) {
        return new ExtractedDocument(List.of(new PageContent(text, null)), 1);
    }

    private static String pageHash(String body, String title) {
        return ContentHash.of(PageMarkdown.render(body, title), "3");
    }

    private static PointId pointId(String name) {
        return PointId.of(UUID.nameUUIDFromBytes(name.getBytes(UTF_8)));
    }

    private static ConfluenceFingerprint pageFingerprint(int version, String contentHash, PointId... pointIds) {
        return new ConfluenceFingerprint(version, contentHash, 3, "111", "Home", HOME_LINK, null, null, null, "page_body",
                List.of(pointIds));
    }

    private static ConfluenceFingerprint attachmentFingerprint(String id, String name, int version, String contentHash,
                                                               PointId... pointIds) {
        return new ConfluenceFingerprint(version, contentHash, 3, "111", "Home", HOME_LINK, id, name, "text/plain", "attachment",
                List.of(pointIds));
    }

    private static ConfluenceFingerprint withPageId(ConfluenceFingerprint fingerprint, String pageId) {
        return new ConfluenceFingerprint(fingerprint.version(), fingerprint.contentHash(), fingerprint.schemaVersion(), pageId,
                fingerprint.title(), fingerprint.webui(), fingerprint.attachmentId(), fingerprint.attachmentName(), fingerprint.mediaType(),
                fingerprint.itemKind(), fingerprint.pointIds());
    }

    private static ConfluenceFingerprint withSchemaVersion(ConfluenceFingerprint fingerprint, int schemaVersion) {
        return new ConfluenceFingerprint(fingerprint.version(), fingerprint.contentHash(), schemaVersion, fingerprint.pageId(),
                fingerprint.title(), fingerprint.webui(), fingerprint.attachmentId(), fingerprint.attachmentName(), fingerprint.mediaType(),
                fingerprint.itemKind(), fingerprint.pointIds());
    }

    private Map<String, ConfluenceFingerprint> storedFingerprints() {
        return fingerprints.loadScope(SCOPE, ConfluenceFingerprint.class);
    }

    private JsonNode storedRecord(String itemKey) {
        return metadata.records.get(recordId(itemKey));
    }

    @SuppressWarnings("unchecked")
    private List<Part> upsertedParts() {
        var records = ArgumentCaptor.forClass(List.class);
        verify(index, atLeastOnce()).upsert(eq(COLLECTION), records.capture());
        return records.getAllValues().stream()
                .flatMap(batch -> ((List<IndexedRecord>) batch).stream())
                .map(record -> (Part) record.payload())
                .toList();
    }

    private static VectorFilter removal(PointId... pointIds) {
        return new VectorFilter(List.of(new HasId(List.of(pointIds)), new FieldCondition("spaceKey", new MatchValue("DEV"))), List.of());
    }

    private List<VectorFilter> removals() {
        var filters = ArgumentCaptor.forClass(VectorFilter.class);
        verify(index, atLeast(0)).deleteByFilter(eq(COLLECTION), filters.capture());
        return filters.getAllValues();
    }
}
