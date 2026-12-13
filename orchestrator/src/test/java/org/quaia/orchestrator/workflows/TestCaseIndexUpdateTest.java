// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncOutcome;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.orchestrator.workflows.RagSyncTrigger.JobStarted;
import org.quaia.orchestrator.workflows.TestCaseIndexUpdate.IndexUpdate.NotUpdated;
import org.quaia.orchestrator.workflows.TestCaseIndexUpdate.IndexUpdate.SyncStillRunning;
import org.quaia.orchestrator.workflows.TestCaseIndexUpdate.IndexUpdate.Updated;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.SyncSource.TEST_CASES;
import static org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus.COMPLETED;
import static org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus.RUNNING;

class TestCaseIndexUpdateTest {
    private static final SyncScope SCOPE = new SyncScope(TEST_CASES.value(), "PROJ");
    private static final JiraSyncRequest REQUEST = new JiraSyncRequest("PROJ");
    private static final Duration SYNC_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration POLL = Duration.ofSeconds(10);

    private final RagSyncTrigger trigger = mock(RagSyncTrigger.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-08T10:00:00Z"));
    private final List<Duration> sleeps = new ArrayList<>();
    private final TestCaseIndexUpdate update = new TestCaseIndexUpdate(trigger, SYNC_TIMEOUT, (InstantSource) now::get,
            (duration, _) -> {
                sleeps.add(duration);
                now.updateAndGet(time -> time.plus(duration));
            });

    @Test
    void update_shouldReportUpdated_whenItsOwnSyncCompletes() {
        when(trigger.triggerUnlessRunning(TEST_CASES, REQUEST)).thenReturn(Optional.of(new JobStarted("op-1")));
        when(trigger.outcomeOf(SCOPE)).thenReturn(Optional.of(outcome(RUNNING)), Optional.of(outcome(COMPLETED)));
        when(trigger.isLocked(SCOPE)).thenReturn(true);

        assertThat(update.update("PROJ")).isEqualTo(new Updated());
        assertThat(sleeps).containsExactly(POLL);
    }

    @Test
    void update_shouldWaitWhileAnotherSyncOfTheProjectRuns_thenRunItsOwn() {
        when(trigger.triggerUnlessRunning(TEST_CASES, REQUEST)).thenReturn(Optional.empty(), Optional.empty(),
                Optional.of(new JobStarted(null)));
        when(trigger.outcomeOf(SCOPE)).thenReturn(Optional.of(outcome(COMPLETED)));

        assertThat(update.update("PROJ")).isEqualTo(new Updated());
        assertThat(sleeps).containsExactly(POLL, POLL);
    }

    @Test
    void update_shouldReportTheSyncStillRunning_whenAnotherSyncHoldsTheLockForFiveMinutes() {
        when(trigger.triggerUnlessRunning(TEST_CASES, REQUEST)).thenReturn(Optional.empty());

        assertThat(update.update("PROJ")).isEqualTo(new SyncStillRunning());
        assertThat(sleeps).hasSize(30).containsOnly(POLL);
        verify(trigger, times(31)).triggerUnlessRunning(TEST_CASES, REQUEST);
    }

    @Test
    void update_shouldReportNotUpdatedWithTheFailure_whenItsSyncCannotStart() {
        when(trigger.triggerUnlessRunning(TEST_CASES, REQUEST)).thenThrow(new HttpFailure(SERVICE_UNAVAILABLE, "No runtime."));

        assertThat(update.update("PROJ")).isEqualTo(new NotUpdated("No runtime."));
    }

    @ParameterizedTest
    @EnumSource(value = SyncStatus.class, names = {"FAILED", "COMPLETED_WITH_ERRORS"})
    void update_shouldReportNotUpdatedWithTheOutcome_whenItsSyncEndsOtherwiseThanCompleted(SyncStatus status) {
        when(trigger.triggerUnlessRunning(TEST_CASES, REQUEST)).thenReturn(Optional.of(new JobStarted(null)));
        when(trigger.outcomeOf(SCOPE)).thenReturn(Optional.of(outcome(status)));

        assertThat(update.update("PROJ")).isEqualTo(new NotUpdated("The sync ended as %s: Ended.".formatted(status)));
    }

    @Test
    void update_shouldReportNotUpdated_whenTheLockOfItsSyncIsGoneAtTwoChecksWithoutAnOutcome() {
        when(trigger.triggerUnlessRunning(TEST_CASES, REQUEST)).thenReturn(Optional.of(new JobStarted(null)));
        when(trigger.outcomeOf(SCOPE)).thenReturn(Optional.of(outcome(RUNNING)));
        when(trigger.isLocked(SCOPE)).thenReturn(true, false, true, false, false);

        assertThat(update.update("PROJ")).isEqualTo(new NotUpdated("The sync ended without an outcome."));
        assertThat(sleeps).hasSize(4);
    }

    @Test
    void update_shouldReportNotUpdated_whenItsSyncHasNoOutcomeWithinTheSyncTimeout() {
        when(trigger.triggerUnlessRunning(TEST_CASES, REQUEST)).thenReturn(Optional.of(new JobStarted(null)));
        when(trigger.outcomeOf(SCOPE)).thenReturn(Optional.empty());
        when(trigger.isLocked(SCOPE)).thenReturn(true);

        assertThat(update.update("PROJ")).isEqualTo(new NotUpdated("The sync did not end within 60 seconds."));
        assertThat(sleeps).hasSize(6);
    }

    private static SyncOutcome outcome(SyncStatus status) {
        return new SyncOutcome(TEST_CASES.value(), SCOPE.key(), status, 0, "Ended.", null, "2026-12-08T10:00:00Z");
    }
}
