// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import io.avaje.inject.BeanScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.SourceSync.SyncResult;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

class OutcomeReporterTest {
    private final MetadataRecords metadataRecords = mock(MetadataRecords.class);
    private final OutcomeReporter reporter = new OutcomeReporter(() -> metadataRecords);

    @BeforeEach
    void stubNoStoredOutcome() {
        when(metadataRecords.read(anyString())).thenReturn(Optional.empty());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> storedOutcome(String recordId) {
        var payload = ArgumentCaptor.forClass(Object.class);
        verify(metadataRecords).write(eq(recordId), payload.capture());
        return (Map<String, Object>) payload.getValue();
    }

    @ParameterizedTest
    @CsvSource({"COMPLETED, 3, completed, Sync completed.",
            "COMPLETED_WITH_ERRORS, 1, completed_with_errors, Sync completed_with_errors."})
    void reportResult_shouldStoreTheRunsStatus_withItsProcessedCount(SyncStatus status, int processed, String value,
                                                                    String message) {
        reporter.reportResult(SyncSource.CONFLUENCE, "DEV", new SyncResult(status, processed));

        assertThat(storedOutcome("sync-outcome-confluence:DEV")).contains(entry("scope", "confluence:DEV"),
                entry("syncType", "confluence"), entry("status", value), entry("message", message), entry("processedCount", processed));
    }

    @Test
    void reportResult_shouldStoreTheSourceValue_asTheSyncTypeAndTheScopesSource() {
        reporter.reportResult(SyncSource.TEST_CASES, "PROJ", new SyncResult(SyncStatus.COMPLETED, 4));

        assertThat(storedOutcome("sync-outcome-test_cases:PROJ")).contains(entry("scope", "test_cases:PROJ"),
                entry("syncType", "test_cases"));
    }

    @Test
    void reportFailure_shouldStoreAFailedOutcome_withTheErrorsMessage_andNothingProcessed() {
        reporter.reportFailure(SyncSource.JIRA, "PROJ", new IllegalStateException("listing failed"));

        assertThat(storedOutcome("sync-outcome-jira:PROJ")).contains(entry("status", "failed"), entry("message", "listing failed"),
                entry("processedCount", 0));
    }

    @Test
    void reportFailure_shouldStoreAnEmptyMessage_forAnErrorWithoutOne() {
        reporter.reportFailure(SyncSource.JIRA, "PROJ", new IllegalStateException());

        assertThat(storedOutcome("sync-outcome-jira:PROJ")).contains(entry("message", ""));
    }

    @Test
    void reportFailure_shouldCutAMessageOverTwoThousandCharacters() {
        reporter.reportFailure(SyncSource.JIRA, "PROJ", new IllegalStateException("%sy".formatted("x".repeat(2000))));

        assertThat(storedOutcome("sync-outcome-jira:PROJ")).contains(entry("message", "x".repeat(2000)));
    }

    @Test
    void reportFailure_shouldNotSplitACharacter_whenItCutsTheMessage() {
        reporter.reportFailure(SyncSource.JIRA, "PROJ", new IllegalStateException("\uD83D\uDCC1".repeat(2001)));

        assertThat(storedOutcome("sync-outcome-jira:PROJ")).contains(entry("message", "\uD83D\uDCC1".repeat(2000)));
    }

    @Test
    void reportFailure_shouldNotThrow_whenTheOutcomeCannotBeStored() {
        doThrow(new IllegalStateException("Qdrant down")).when(metadataRecords).write(anyString(), any());

        assertThatCode(() -> reporter.reportFailure(SyncSource.JIRA, "PROJ", new IllegalStateException("sync failed")))
                .doesNotThrowAnyException();
    }

    @Test
    void beanScope_shouldHoldTheReporter_onTheSyncConfiguration() {
        var config = new RagSyncConfig(environment(Map.of()));

        try (var scope = BeanScope.builder().bean(RagSyncConfig.class, config).bean(AgentConfig.class, config).build()) {
            assertThat(scope.get(OutcomeReporter.class)).isSameAs(scope.get(OutcomeReporter.class));
        }
    }
}
