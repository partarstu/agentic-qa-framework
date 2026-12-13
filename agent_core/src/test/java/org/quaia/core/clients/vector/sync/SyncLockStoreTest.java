// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Acquired;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Held;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncLockStore.SyncLockHeldException;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class SyncLockStoreTest {
    private static final SyncScope SCOPE = new SyncScope("jira", "PROJ");
    private static final String LOCK_ID = "sync-lock-jira:PROJ";
    private static final Instant NOW = Instant.parse("2026-11-16T08:00:00.250Z");
    private static final double NOW_SECONDS = 1_794_816_000.25;
    private static final Duration TTL = Duration.ofSeconds(3600);
    private static final Duration START_ALLOWANCE = Duration.ofSeconds(300);

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private InMemoryMetadataRecords metadata;
    private SyncLockStore store;

    @BeforeEach
    void setUp() {
        metadata = new InMemoryMetadataRecords();
        store = new SyncLockStore(metadata.mock, TTL, START_ALLOWANCE, clock::get);
    }

    private String acquiredToken() {
        return switch (store.acquire(SCOPE)) {
            case Acquired(var lock) -> lock.holderToken();
            case Held _ -> throw new AssertionError("The lock was not acquired");
        };
    }

    private void storeLock(String token, double acquiredAt, double expiresAt, boolean started) {
        var lock = new LinkedHashMap<String, Object>();
        lock.put("kind", "sync-lock");
        lock.put("scope", "jira:PROJ");
        lock.put("holderToken", token);
        lock.put("acquiredAt", acquiredAt);
        lock.put("expiresAt", expiresAt);
        lock.put("started", started);
        metadata.store(LOCK_ID, lock);
    }

    @Nested
    class Acquire {

        @Test
        void acquire_shouldStoreANewUnstartedLockWithARandomUrlSafeToken_whenNoLockIsStored() {
            var state = store.acquire(SCOPE);

            assertThat(state).isInstanceOf(Acquired.class);
            var lock = ((Acquired) state).lock();
            assertThat(lock.holderToken()).hasSize(43).matches("[A-Za-z0-9_-]+");
            assertThat(lock.started()).isFalse();
            var stored = metadata.records.get(LOCK_ID);
            assertThat(stored.properties()).extracting(Map.Entry::getKey)
                    .containsExactly("kind", "scope", "holderToken", "acquiredAt", "expiresAt", "started");
            assertThat(stored.path("kind").asText()).isEqualTo("sync-lock");
            assertThat(stored.path("scope").asText()).isEqualTo("jira:PROJ");
            assertThat(stored.path("holderToken").asText()).isEqualTo(lock.holderToken());
            assertThat(stored.path("acquiredAt").isFloatingPointNumber()).isTrue();
            assertThat(stored.path("acquiredAt").asDouble()).isEqualTo(NOW_SECONDS);
            assertThat(stored.path("expiresAt").asDouble()).isEqualTo(NOW_SECONDS + 3600);
            assertThat(stored.path("started").asBoolean(true)).isFalse();
        }

        @Test
        void acquire_shouldGiveEveryLockAnotherToken() {
            var first = acquiredToken();
            clock.set(NOW.plus(TTL));

            assertThat(acquiredToken()).isNotEqualTo(first);
        }

        @Test
        void acquire_shouldReportTheLiveLock_withoutWriting_whenAnotherRequestHoldsIt() {
            var first = acquiredToken();

            var second = store.acquire(SCOPE);

            assertThat(second).isInstanceOf(Held.class);
            assertThat(((Held) second).liveLock().holderToken()).isEqualTo(first);
            verify(metadata.mock).write(anyString(), any());
        }

        @Test
        void acquire_shouldTakeOverAnExpiredLock() {
            storeLock("old", NOW_SECONDS - 7200, NOW_SECONDS - 1, true);

            var messages = loggedMessagesOf(SyncLockStore.class, () -> assertThat(acquiredToken()).isNotEqualTo("old"));

            assertThat(metadata.records.get(LOCK_ID).path("holderToken").asText()).isNotEqualTo("old");
            assertThat(messages).singleElement().asString().startsWith("Taking over the stale sync lock of jira:PROJ");
        }

        @Test
        void acquire_shouldTakeOverALock_thatExpiresThisVeryMoment() {
            storeLock("old", NOW_SECONDS - 3600, NOW_SECONDS, true);

            assertThat(store.acquire(SCOPE)).isInstanceOf(Acquired.class);
        }

        @ParameterizedTest
        @ValueSource(doubles = {300, 400})
        void acquire_shouldTakeOverAnUnstartedLock_onceTheStartAllowanceHasPassed(double secondsSinceAcquisition) {
            storeLock("old", NOW_SECONDS - secondsSinceAcquisition, NOW_SECONDS + 3000, false);

            assertThat(store.acquire(SCOPE)).isInstanceOf(Acquired.class);
        }

        @Test
        void acquire_shouldKeepAnUnstartedLock_withinTheStartAllowance() {
            acquiredToken();
            clock.set(NOW.plusSeconds(299));

            assertThat(store.acquire(SCOPE)).isInstanceOf(Held.class);
        }

        @Test
        void acquire_shouldKeepAStartedLock_pastTheStartAllowance_untilItExpires() {
            storeLock("old", NOW_SECONDS - 3000, NOW_SECONDS + 600, true);

            assertThat(store.acquire(SCOPE)).isInstanceOf(Held.class);
        }

        @Test
        void acquire_shouldTakeOverAStoredLockWithoutItsTimes_asExpired() {
            metadata.store(LOCK_ID, Map.of("kind", "sync-lock", "holderToken", "old"));

            assertThat(store.acquire(SCOPE)).isInstanceOf(Acquired.class);
        }
    }

    @Nested
    class Holder {

        @Test
        void isHolder_shouldBeTrueForTheToken_andFalseForAnother() {
            var token = acquiredToken();

            assertThat(store.isHolder(SCOPE, token)).isTrue();
            assertThat(store.isHolder(SCOPE, "someone-else")).isFalse();
        }

        @Test
        void isHolder_shouldBeFalse_whenNoLockIsStored() {
            assertThat(store.isHolder(SCOPE, "token")).isFalse();
        }

        @Test
        void isLocked_shouldBeTrueOnlyWhileALiveLockHoldsTheScope() {
            assertThat(store.isLocked(SCOPE)).isFalse();
            acquiredToken();
            assertThat(store.isLocked(SCOPE)).isTrue();

            clock.set(NOW.plus(START_ALLOWANCE));

            assertThat(store.isLocked(SCOPE)).as("an unstarted lock past the start allowance").isFalse();
        }

        @Test
        void markStarted_shouldMarkTheLockStarted_andRenewItForAWholeTtlFromNow() {
            var token = acquiredToken();
            clock.set(NOW.plusSeconds(120));

            assertThat(store.markStarted(SCOPE, token)).isTrue();

            var stored = metadata.records.get(LOCK_ID);
            assertThat(stored.path("started").asBoolean()).isTrue();
            assertThat(stored.path("expiresAt").asDouble()).isEqualTo(NOW_SECONDS + 120 + 3600);
            assertThat(stored.path("acquiredAt").asDouble()).isEqualTo(NOW_SECONDS);
            assertThat(stored.path("holderToken").asText()).isEqualTo(token);
        }

        @Test
        void markStarted_shouldChangeNothing_forAnotherToken() {
            acquiredToken();
            var before = metadata.records.get(LOCK_ID).deepCopy();

            assertThat(store.markStarted(SCOPE, "someone-else")).isFalse();
            assertThat(metadata.records.get(LOCK_ID)).isEqualTo(before);
        }

        @Test
        void markStarted_shouldFail_whenNoLockIsStored() {
            assertThat(store.markStarted(SCOPE, "token")).isFalse();
            assertThat(metadata.records).isEmpty();
        }

        @Test
        void release_shouldDeleteTheLock_onlyForItsHolder() {
            var token = acquiredToken();

            assertThat(store.release(SCOPE, "someone-else")).isFalse();
            verify(metadata.mock, never()).delete(anyString());
            assertThat(store.release(SCOPE, token)).isTrue();
            assertThat(metadata.records).doesNotContainKey(LOCK_ID);
        }

        @Test
        void read_shouldGiveTheStoredLock_withoutItsTokenInItsText() {
            var token = acquiredToken();

            var lock = store.read(SCOPE).orElseThrow();

            assertThat(lock.holderToken()).isEqualTo(token);
            assertThat(lock.toString()).doesNotContain(token);
        }
    }

    @Nested
    class HoldForRun {

        @Test
        void holdForRun_shouldConfirmTheIssuedToken_andReleaseTheLockOnClose() {
            var token = acquiredToken();

            try (var held = store.holdForRun(SCOPE, token)) {
                assertThat(held.token()).isEqualTo(token);
                assertThat(metadata.records.get(LOCK_ID).path("started").asBoolean()).isTrue();
                held.verifyHolder();
            }

            assertThat(metadata.records).doesNotContainKey(LOCK_ID);
        }

        @Test
        void holdForRun_shouldStopBeforeAnyWrite_whenTheIssuedTokenWasTakenOver() {
            acquiredToken();
            var before = metadata.records.get(LOCK_ID).deepCopy();

            var messages = loggedMessagesOf(SyncLockStore.class, () -> assertThatThrownBy(() -> store.holdForRun(SCOPE, "lost-token"))
                    .isInstanceOf(LockLostException.class)
                    .hasMessage("Lock for scope jira:PROJ was taken over before the run started."));

            assertThat(messages).containsExactly("Runner no longer holds the lock for jira:PROJ; aborting without writes.");
            assertThat(metadata.records.get(LOCK_ID)).isEqualTo(before);
        }

        @ParameterizedTest
        @ValueSource(strings = {""})
        @NullSource
        void holdForRun_shouldAcquireTheLock_whenTheRunBringsNoToken(String noToken) {
            try (var held = store.holdForRun(SCOPE, noToken)) {
                assertThat(held.token()).isEqualTo(metadata.records.get(LOCK_ID).path("holderToken").asText()).isNotEmpty();
                assertThat(held.toString()).doesNotContain(held.token());
            }

            assertThat(metadata.records).doesNotContainKey(LOCK_ID);
        }

        @Test
        void holdForRun_shouldNotStart_whenARunWithoutATokenFindsTheScopeLocked() {
            var liveToken = acquiredToken();

            assertThatThrownBy(() -> store.holdForRun(SCOPE, null))
                    .isInstanceOf(SyncLockHeldException.class)
                    .hasMessage("Another sync already holds the lock for jira:PROJ.");
            assertThat(metadata.records.get(LOCK_ID).path("holderToken").asText()).isEqualTo(liveToken);
        }

        @Test
        void verifyHolder_shouldStopTheRun_onceAnotherRequestTookTheLockOver() {
            try (var held = store.holdForRun(SCOPE, null)) {
                clock.set(NOW.plus(TTL));
                acquiredToken();

                assertThatThrownBy(held::verifyHolder)
                        .isInstanceOf(LockLostException.class)
                        .hasMessage("Lock for scope jira:PROJ was taken over; this run stops without further writes.");
            }
        }

        @Test
        void close_shouldOnlyLog_andKeepTheNewHoldersLock_whenTheLockWasTakenOver() {
            var held = store.holdForRun(SCOPE, null);
            clock.set(NOW.plus(TTL));
            var newToken = acquiredToken();

            var messages = loggedMessagesOf(SyncLockStore.class, held::close);

            assertThat(messages).containsExactly("Lock for jira:PROJ was not released by this runner; it was taken over.");
            assertThat(metadata.records.get(LOCK_ID).path("holderToken").asText()).isEqualTo(newToken);
        }
    }
}
