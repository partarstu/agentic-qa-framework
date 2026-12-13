// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.rag.sync.ConfluenceSync;
import org.quaia.rag.sync.JiraSync;
import org.quaia.rag.sync.SourceSync.SyncResult;
import org.quaia.rag.sync.TestLocks;
import org.quaia.rag.sync.SharePointSync;
import org.quaia.rag.sync.SyncRun;
import org.quaia.rag.sync.TestCaseSync;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagSyncCliTest {
    @Mock
    private SyncRun syncRun;
    @Mock
    private JiraSync jiraSync;
    @Mock
    private TestCaseSync testCaseSync;
    @Mock
    private ConfluenceSync confluenceSync;
    @Mock
    private SharePointSync sharePointSync;
    @Mock
    private EgressWait egressWait;
    @Captor
    private ArgumentCaptor<SyncRequest> request;
    private final StringWriter standardOutput = new StringWriter();
    private final StringWriter standardError = new StringWriter();
    private CommandLine commandLine;

    @BeforeEach
    void createCommandLine() {
        var cli = new RagSyncCli(syncRun, jiraSync, testCaseSync, confluenceSync, sharePointSync, egressWait);
        commandLine = RagSyncCli.commandLineOf(cli)
                .setOut(new PrintWriter(standardOutput, true))
                .setErr(new PrintWriter(standardError, true));
    }

    @Test
    void commandLine_shouldNameItsSubcommandsByTheSyncSourceValues() {
        var sourceValues = Arrays.stream(SyncSource.values()).map(SyncSource::value).toList();

        assertThat(commandLine.getSubcommands().keySet()).containsExactlyInAnyOrderElementsOf(sourceValues);
    }

    @Test
    void jira_shouldRunTheJiraSyncUnderTheLockToken_printTheResult_andExitWithZero_whenTheRunCompleted() {
        when(syncRun.run(jiraSync, new JiraSyncRequest("PROJ"), "token-1")).thenReturn(new SyncResult(SyncStatus.COMPLETED, 3));

        int exitCode = commandLine.execute("jira", "--project-key", "PROJ", "--lock-token", "token-1");

        assertThat(exitCode).isZero();
        assertThat(standardOutput.toString()).isEqualToIgnoringNewLines("""
                Sync of jira scope PROJ completed: {"status":"completed","processedCount":3}""");
    }

    @Test
    void testCases_shouldRunTheTestCaseSyncForTheProject_printTheResult_andExitWithZero_whenTheRunCompleted() {
        when(syncRun.run(testCaseSync, new JiraSyncRequest("PROJ"), null)).thenReturn(new SyncResult(SyncStatus.COMPLETED, 4));

        assertThat(commandLine.execute("test_cases", "--project-key", "PROJ")).isZero();
        assertThat(standardOutput.toString()).isEqualToIgnoringNewLines("""
                Sync of test_cases scope PROJ completed: {"status":"completed","processedCount":4}""");
    }

    @Test
    void testCases_shouldWaitForTheSourceSystem_beforeTheSyncStarts() throws Exception {
        when(testCaseSync.source()).thenReturn(SyncSource.TEST_CASES);
        when(syncRun.run(testCaseSync, new JiraSyncRequest("PROJ"), null)).thenReturn(new SyncResult(SyncStatus.COMPLETED, 1));

        commandLine.execute("test_cases", "--project-key", "PROJ");

        var order = inOrder(egressWait, syncRun);
        order.verify(egressWait).awaitSource(SyncSource.TEST_CASES);
        order.verify(syncRun).run(testCaseSync, new JiraSyncRequest("PROJ"), null);
    }

    @Test
    void testCases_shouldExitWithOneWithoutSyncing_whenTheWaitForTheSourceIsInterrupted() throws Exception {
        when(testCaseSync.source()).thenReturn(SyncSource.TEST_CASES);
        doThrow(new InterruptedException()).when(egressWait).awaitSource(SyncSource.TEST_CASES);

        assertThat(commandLine.execute("test_cases", "--project-key", "PROJ")).isEqualTo(1);

        assertThat(Thread.interrupted()).isTrue();
        assertThat(standardError.toString()).contains("interrupted while waiting for the source");
        verifyNoInteractions(syncRun);
    }

    @Test
    void confluence_shouldRunTheConfluenceSyncWithoutAToken_forTheSpaceOfItsArguments() {
        var confluenceRequest = ArgumentCaptor.forClass(ConfluenceSyncRequest.class);
        when(syncRun.run(eq(confluenceSync), confluenceRequest.capture(), isNull())).thenReturn(new SyncResult(SyncStatus.COMPLETED, 2));

        assertThat(commandLine.execute("confluence", "--space-key", "~DEV", "--attachment-name-pattern", ".*\\.pdf")).isZero();

        assertThat(confluenceRequest.getValue()).isEqualTo(new ConfluenceSyncRequest("~DEV", null, ".*\\.pdf", false));
        assertThat(standardOutput.toString()).startsWith("Sync of confluence scope ~DEV completed: ");
    }

    @Test
    void confluence_shouldBuildTheRequestOfEveryOption() {
        when(syncRun.run(any(), request.capture(), eq("tok"))).thenReturn(new SyncResult(SyncStatus.COMPLETED, 1));

        commandLine.execute("confluence", "--space-key", "DEV", "--page-id", "42", "--attachment-name-pattern", "^spec", "--skip-page-body",
                "--lock-token", "tok");

        assertThat(request.getValue()).isEqualTo(new ConfluenceSyncRequest("DEV", 42L, "^spec", true));
    }

    @Test
    void sharepoint_shouldRunTheSharePointSync_withTheRequestOfEveryOption() {
        when(syncRun.run(sharePointSync, new SharePointSyncRequest("d-1", "Docs", "^spec"), null))
                .thenReturn(new SyncResult(SyncStatus.COMPLETED, 1));

        int exitCode = commandLine.execute("sharepoint", "--drive-id", "d-1", "--folder-path", "Docs", "--attachment-name-pattern",
                "^spec");

        assertThat(exitCode).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"jira --project-key PROJ", "test_cases --project-key PROJ", "confluence --space-key DEV",
            "sharepoint --drive-id d-1"})
    void everySubcommand_shouldExitWithTwo_whenTheRunFinishedWithItemFailures(String arguments) {
        when(syncRun.run(any(), any(), isNull())).thenReturn(new SyncResult(SyncStatus.COMPLETED_WITH_ERRORS, 1));

        assertThat(commandLine.execute(arguments.split(" "))).isEqualTo(2);
        assertThat(standardOutput.toString()).contains(" completed: {\"status\":\"completed_with_errors\"");
    }

    @Test
    void execute_shouldExitWithThree_andNameTheLostLock_whenTheRunLostItsLock() {
        var lockLost = TestLocks.lockLost();
        when(syncRun.run(eq(jiraSync), any(), eq("stale"))).thenThrow(lockLost);

        assertThat(commandLine.execute("jira", "--project-key", "PROJ", "--lock-token", "stale")).isEqualTo(3);
        assertThat(standardError.toString())
                .isEqualToIgnoringNewLines("Lock lost: Lock for scope jira:PROJ was taken over before the run started.");
    }

    @Test
    void execute_shouldExitWithOne_andSayTheSyncDidNotStart_whenAnotherSyncHoldsTheLock() {
        var lockHeld = TestLocks.lockHeld();
        when(syncRun.run(eq(jiraSync), any(), isNull())).thenThrow(lockHeld);

        assertThat(commandLine.execute("jira", "--project-key", "PROJ")).isEqualTo(1);
        assertThat(standardError.toString())
                .isEqualToIgnoringNewLines("Sync not started: Another sync already holds the lock for jira:PROJ.");
    }

    @Test
    void execute_shouldExitWithOne_andPrintTheStackTrace_whenTheRunFailsOtherwise() {
        when(syncRun.run(any(), any(), isNull())).thenThrow(new IllegalStateException("listing failed"));

        assertThat(commandLine.execute("test_cases", "--project-key", "PROJ")).isEqualTo(1);
        assertThat(standardError.toString()).startsWith("java.lang.IllegalStateException: listing failed").contains("\tat ");
        assertThat(standardOutput.toString()).isEmpty();
    }

    @Test
    void execute_shouldExitWithOne_andPrintTheStackTrace_whenTheRunEndsWithAnError() {
        when(syncRun.run(eq(jiraSync), any(), isNull())).thenThrow(new OutOfMemoryError("Java heap space"));

        assertThat(commandLine.execute("jira", "--project-key", "PROJ")).isEqualTo(1);
        assertThat(standardError.toString()).startsWith("java.lang.OutOfMemoryError: Java heap space");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "jira --project-key proj | projectKey 'proj' does not match",
            "test_cases --project-key PROJ;DROP | projectKey 'PROJ;DROP' does not match",
            "confluence --space-key DEV --page-id 0 | pageId 0 is not a positive number",
            "confluence --space-key DEV --page-id abc | Invalid value for option '--page-id'",
            "confluence --space-key DE/V | spaceKey 'DE/V' does not match",
            "sharepoint --drive-id a/b | driveId 'a/b' does not match",
            "sharepoint --drive-id d-1 --attachment-name-pattern ( | Invalid name pattern"})
    void execute_shouldExitWithAUsageError_namingTheReason_beforeAnyRun_whenAnArgumentIsInvalid(String arguments, String reason) {
        assertThat(commandLine.execute(arguments.split(" "))).isEqualTo(2);

        assertThat(standardError.toString()).contains(reason).contains("Usage: cli ").doesNotContain("\u001B[");
        verifyNoInteractions(syncRun);
    }

    @ParameterizedTest
    @ValueSource(strings = {"--help", "-h", "jira --help", "test_cases -h", "confluence --help", "sharepoint --help"})
    void execute_shouldPrintTheUsageAndSucceed_whenHelpIsRequested(String arguments) {
        assertThat(commandLine.execute(arguments.split(" "))).isEqualTo(0);
        assertThat(standardOutput.toString()).startsWith("Usage: ").contains("--help");
        verifyNoInteractions(syncRun);
    }

    @Test
    void execute_shouldExitWithAUsageError_whenTheSubcommandIsMissing() {
        assertThat(commandLine.execute()).isEqualTo(2);
        verifyNoInteractions(syncRun);
    }

    @Test
    void execute_shouldExitWithAUsageError_whenTheSubcommandIsUnknown() {
        assertThat(commandLine.execute("jira_issues", "--project-key", "PROJ")).isEqualTo(2);
        verifyNoInteractions(syncRun);
    }

    @Test
    void execute_shouldExitWithAUsageError_whenTheScopeOptionIsMissing() {
        assertThat(commandLine.execute("confluence", "--page-id", "123")).isEqualTo(2);
        assertThat(standardError.toString()).contains("--space-key");
        verifyNoInteractions(syncRun);
    }

    @Test
    void execute_shouldExitWithAUsageError_whenAnOptionIsUnknown() {
        assertThat(commandLine.execute("jira", "--project-key", "PROJ", "--space-key", "DEV")).isEqualTo(2);
        verifyNoInteractions(syncRun);
    }
}
