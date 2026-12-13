// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Acquired;
import org.quaia.core.clients.vector.sync.SyncLockStore;
import org.quaia.core.clients.vector.sync.SyncLockStore.HeldLock;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockRecord;
import org.quaia.core.clients.vector.sync.SyncLockStore.SyncLockHeldException;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

class SyncRunTest {
    private static final SyncScope SCOPE = new SyncScope("jira", "PROJ");
    private static final JiraSyncRequest REQUEST = new JiraSyncRequest("PROJ");

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final SyncLockStore locks = new SyncLockStore(metadata.mock, Duration.ofHours(1), Duration.ofMinutes(5));
    private final OutcomeReporter outcomeReporter = mock(OutcomeReporter.class);
    private final JiraSync jiraSync = mock(JiraSync.class);
    private final List<Optional<LockRecord>> locksDuringSync = new ArrayList<>();
    private SyncRun syncRun;

    @BeforeEach
    void setUp() {
        syncRun = new SyncRun(new RagSyncConfig(environment(Map.of())), () -> metadata.mock, outcomeReporter);
        when(jiraSync.source()).thenReturn(SyncSource.JIRA);
    }

    @Test
    void run_shouldAcquireTheLockForARunWithoutAToken_releaseItAfterwards_andReportTheResult() {
        var result = new SyncResult(SyncStatus.COMPLETED, 3);
        when(jiraSync.sync(any(), any())).thenAnswer(call -> {
            locksDuringSync.add(locks.read(SCOPE));
            return result;
        });

        assertThat(syncRun.run(jiraSync, REQUEST, null)).isEqualTo(result);

        assertThat(locksDuringSync).singleElement().satisfies(lock -> assertThat(lock).isPresent());
        assertThat(locks.read(SCOPE)).isEmpty();
        verify(outcomeReporter).reportResult(SyncSource.JIRA, "PROJ", result);
        verify(outcomeReporter, never()).reportFailure(any(), any(), any());
    }

    @Test
    void run_shouldConfirmTheLockOfTheOrchestratorsToken_handItToTheSync_andReleaseIt() {
        var token = acquiredToken();
        when(jiraSync.sync(any(), any())).thenAnswer(call -> {
            assertThat(call.<HeldLock>getArgument(1).token()).isEqualTo(token);
            locksDuringSync.add(locks.read(SCOPE));
            return new SyncResult(SyncStatus.COMPLETED, 0);
        });

        syncRun.run(jiraSync, REQUEST, token);

        assertThat(locksDuringSync).singleElement().satisfies(lock -> assertThat(lock).hasValueSatisfying(
                record -> assertThat(record.started()).isTrue()));
        assertThat(locks.read(SCOPE)).isEmpty();
    }

    @Test
    void run_shouldStopBeforeTheSync_andReportTheFailure_whenTheTokenLostTheLock() {
        acquiredToken();

        assertThatThrownBy(() -> syncRun.run(jiraSync, REQUEST, "stale"))
                .isInstanceOf(LockLostException.class)
                .hasMessage("Lock for scope jira:PROJ was taken over before the run started.");

        verify(jiraSync, never()).sync(any(), any());
        verify(outcomeReporter).reportFailure(any(), any(), any(LockLostException.class));
        assertThat(locks.read(SCOPE)).isPresent();
    }

    @Test
    void run_shouldNotStart_andReportTheFailure_whenAnotherSyncHoldsTheLockOfARunWithoutAToken() {
        var token = acquiredToken();

        assertThatThrownBy(() -> syncRun.run(jiraSync, REQUEST, null))
                .isInstanceOf(SyncLockHeldException.class)
                .hasMessage("Another sync already holds the lock for jira:PROJ.");

        verify(jiraSync, never()).sync(any(), any());
        verify(outcomeReporter).reportFailure(any(), any(), any(SyncLockHeldException.class));
        assertThat(locks.read(SCOPE)).hasValueSatisfying(lock -> assertThat(lock.holderToken()).isEqualTo(token));
    }

    @Test
    void run_shouldReleaseTheLock_reportTheFailure_andRethrowIt_whenTheSyncFails() {
        var failure = new IllegalStateException("Jira configuration is missing (JIRA_URL, JIRA_USERNAME, or JIRA_API_TOKEN).");
        when(jiraSync.sync(any(), any())).thenThrow(failure);

        assertThatThrownBy(() -> syncRun.run(jiraSync, REQUEST, null)).isSameAs(failure);

        verify(outcomeReporter).reportFailure(SyncSource.JIRA, "PROJ", failure);
        assertThat(locks.read(SCOPE)).isEmpty();
    }

    @Test
    void run_shouldReleaseTheLock_reportTheFailure_andRethrowIt_whenTheSyncEndsWithAnError() {
        var error = new StackOverflowError("deep");
        when(jiraSync.sync(any(), any())).thenThrow(error);

        assertThatThrownBy(() -> syncRun.run(jiraSync, REQUEST, null)).isSameAs(error);

        verify(outcomeReporter).reportFailure(SyncSource.JIRA, "PROJ", error);
        assertThat(locks.read(SCOPE)).isEmpty();
    }

    @Test
    void run_shouldRethrowTheFailureOfTheRun_withTheFailureOfItsReportSuppressed_whenTheReportFails() {
        var failure = new IllegalStateException("Jira answered 500");
        var reportFailure = new IllegalStateException("Qdrant is down");
        when(jiraSync.sync(any(), any())).thenThrow(failure);
        doThrow(reportFailure).when(outcomeReporter).reportFailure(SyncSource.JIRA, "PROJ", failure);

        assertThatThrownBy(() -> syncRun.run(jiraSync, REQUEST, null)).isSameAs(failure);

        assertThat(failure.getSuppressed()).containsExactly(reportFailure);
    }

    @ParameterizedTest
    @EnumSource(SyncStatus.class)
    void exitCode_shouldBeZeroForACleanRunOnly_andTwoForAnyOtherStatus(SyncStatus status) {
        assertThat(SyncRun.exitCode(new SyncResult(status, 1))).isEqualTo(status == SyncStatus.COMPLETED ? 0 : 2);
    }

    private String acquiredToken() {
        return ((Acquired) locks.acquire(SCOPE)).lock().holderToken();
    }
}
