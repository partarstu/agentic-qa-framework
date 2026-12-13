// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncOutcome;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class SyncOutcomeStoreTest {
    private static final SyncScope SCOPE = new SyncScope("jira", "PROJ");
    private static final String OUTCOME_ID = "sync-outcome-jira:PROJ";
    private static final String EARLIER_START = "2026-01-01T00:00:00+00:00";
    private static final String NOW = "2026-11-16T08:05:03.120000+00:00";

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final SyncOutcomeStore store = new SyncOutcomeStore(metadata.mock, () -> Instant.parse("2026-11-16T08:05:03.12Z"));

    @Test
    void write_shouldStoreTheOutcome_keepingTheStartOfTheStoredRun() {
        metadata.store(OUTCOME_ID, Map.of("kind", "sync-outcome", "status", "running", "startedAt", EARLIER_START));

        store.write(SCOPE, SyncStatus.COMPLETED, "done", 2, "jira");

        var stored = metadata.records.get(OUTCOME_ID);
        assertThat(stored.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
                "kind", "scope", "syncType", "status", "processedCount", "message", "startedAt", "updatedAt");
        assertThat(stored.path("kind").asText()).isEqualTo("sync-outcome");
        assertThat(stored.path("scope").asText()).isEqualTo("jira:PROJ");
        assertThat(stored.path("syncType").asText()).isEqualTo("jira");
        assertThat(stored.path("status").asText()).isEqualTo("completed");
        assertThat(stored.path("message").asText()).isEqualTo("done");
        assertThat(stored.path("processedCount").asInt()).isEqualTo(2);
        assertThat(stored.path("startedAt").asText()).isEqualTo(EARLIER_START);
        assertThat(stored.path("updatedAt").asText()).isEqualTo(NOW);
    }

    @Test
    void all_shouldReadTheStoredOutcomeOfEveryScope_andNoOtherRecord() {
        store.write(SCOPE, SyncStatus.COMPLETED, "done", 2, "jira");
        store.write(new SyncScope("confluence", "SPACE"), SyncStatus.RUNNING, "Sync start requested.", 0, null);
        metadata.store("sync-lock-jira:PROJ", Map.of("kind", "sync-lock", "scope", "jira:PROJ"));

        assertThat(store.all()).containsExactlyInAnyOrder(
                new SyncOutcome("jira", "jira:PROJ", SyncStatus.COMPLETED, 2, "done", NOW, NOW),
                new SyncOutcome("confluence", "confluence:SPACE", SyncStatus.RUNNING, 0, "Sync start requested.", NOW, NOW));
    }

    @Test
    void of_shouldReadTheStoredOutcomeOfTheScope_andNothingForAnotherScope() {
        store.write(SCOPE, SyncStatus.FAILED, "refused", 0, "jira");

        assertThat(store.of(SCOPE)).contains(new SyncOutcome("jira", "jira:PROJ", SyncStatus.FAILED, 0, "refused", NOW, NOW));
        assertThat(store.of(new SyncScope("jira", "OTHER"))).isEmpty();
    }

    @Test
    void all_shouldSkipAMalformedStoredOutcome() {
        store.write(SCOPE, SyncStatus.COMPLETED, "done", 2, "jira");
        metadata.store("sync-outcome-confluence:SPACE", Map.of("kind", "sync-outcome", "scope", "confluence:SPACE"));

        assertThat(store.all()).extracting(SyncOutcome::scope).containsExactly("jira:PROJ");
    }

    @Test
    void write_shouldStartANewRunNow_whenTheOutcomeIsRunning() {
        metadata.store(OUTCOME_ID, Map.of("startedAt", EARLIER_START));

        store.write(SCOPE, SyncStatus.RUNNING, "Sync start requested.", 0, "jira");

        var stored = metadata.records.get(OUTCOME_ID);
        assertThat(stored.path("startedAt").asText()).isEqualTo(NOW);
        assertThat(stored.path("updatedAt").asText()).isEqualTo(NOW);
    }

    @Test
    void write_shouldStartTheRunNow_whenNoRunIsStored() {
        store.write(SCOPE, SyncStatus.FAILED, "boom", 0, "jira");

        assertThat(metadata.records.get(OUTCOME_ID).path("startedAt").asText()).isEqualTo(NOW);
    }

    @Test
    void write_shouldKeepAStoredEmptyStart() {
        var stored = new HashMap<String, Object>();
        stored.put("startedAt", null);
        metadata.store(OUTCOME_ID, stored);

        store.write(SCOPE, SyncStatus.COMPLETED, "done", 1, "jira");

        assertThat(metadata.records.get(OUTCOME_ID).path("startedAt").isNull()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(SyncStatus.class)
    void write_shouldStoreEachStatusAsItsValue(SyncStatus status) {
        store.write(SCOPE, status, "m", 0, "jira");

        assertThat(metadata.records.get(OUTCOME_ID).path("status").asText()).isEqualTo(status.value());
    }

    @ParameterizedTest
    @NullAndEmptySource
    void write_shouldTakeTheScopesSourceAsTheSyncType_whenNoneIsGiven(String syncType) {
        store.write(new SyncScope("confluence", "DEV"), SyncStatus.COMPLETED, "done", 0, syncType);

        assertThat(metadata.records.get("sync-outcome-confluence:DEV").path("syncType").asText()).isEqualTo("confluence");
    }

    @Test
    void write_shouldOnlyLog_whenTheOutcomeCannotBeStored() {
        doThrow(new IllegalStateException("Qdrant down")).when(metadata.mock).write(anyString(), any());

        var messages = loggedMessagesOf(SyncOutcomeStore.class,
                () -> assertThatCode(() -> store.write(SCOPE, SyncStatus.COMPLETED, "done", 0, "jira")).doesNotThrowAnyException());

        assertThat(messages).containsExactly("Unable to persist sync outcome for jira:PROJ.");
    }

    @Test
    void write_shouldOnlyLog_whenTheStoredOutcomeCannotBeRead() {
        doThrow(new IllegalStateException("Qdrant down")).when(metadata.mock).read(anyString());

        var messages = loggedMessagesOf(SyncOutcomeStore.class,
                () -> assertThatCode(() -> store.write(SCOPE, SyncStatus.COMPLETED, "done", 0, "jira")).doesNotThrowAnyException());

        assertThat(messages).containsExactly("Unable to persist sync outcome for jira:PROJ.");
        assertThat(metadata.records).isEmpty();
    }

    @Nested
    class SyncOutcomeTests {
        private static final String UPDATED_AT = "2026-11-16T10:00:00+00:00";

        @Test
        void outcome_shouldTakeAnEmptyMessage_whenItHasNone() {
            var outcome = new SyncOutcome("jira", "jira:PROJ", SyncStatus.COMPLETED, 0, null, null, UPDATED_AT);

            assertThat(outcome.message()).isEmpty();
        }

        @Test
        void outcome_shouldKeepAMessageLongerThanAPostedOneMayBe_asTheStoreWritesIt() {
            var message = "x".repeat(SyncOutcome.MAX_MESSAGE_LENGTH + 1);

            assertThat(new SyncOutcome("jira", "jira:PROJ", SyncStatus.FAILED, 0, message, null, UPDATED_AT).message()).isEqualTo(message);
        }

        @ParameterizedTest
        @NullAndEmptySource
        void outcome_shouldBeRefused_withoutASyncType(String syncType) {
            assertThatThrownBy(() -> new SyncOutcome(syncType, "jira:PROJ", SyncStatus.FAILED, 0, "", null, UPDATED_AT))
                    .hasMessageStartingWith("syncType ");
        }

        @ParameterizedTest
        @NullAndEmptySource
        void outcome_shouldBeRefused_withoutAScope(String scope) {
            assertThatThrownBy(() -> new SyncOutcome("jira", scope, SyncStatus.FAILED, 0, "", null, UPDATED_AT))
                    .hasMessageStartingWith("scope ");
        }

        @Test
        void outcome_shouldBeRefused_withoutAStatusOrAnUpdateTime() {
            assertThatThrownBy(() -> new SyncOutcome("jira", "jira:PROJ", null, 0, "", null, UPDATED_AT))
                    .isInstanceOf(NullPointerException.class).hasMessage("status is required");
            assertThatThrownBy(() -> new SyncOutcome("jira", "jira:PROJ", SyncStatus.FAILED, 0, "", null, null))
                    .isInstanceOf(NullPointerException.class).hasMessage("updatedAt is required");
        }

        @Test
        void outcome_shouldBeRefused_withANegativeCount() {
            assertThatThrownBy(() -> new SyncOutcome("jira", "jira:PROJ", SyncStatus.FAILED, -1, "", null, UPDATED_AT))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("processedCount -1 must not be negative");
        }
    }
}
