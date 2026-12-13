// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import io.avaje.inject.BeanScope;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockLostException;
import org.quaia.core.clients.vector.sync.SyncLockStore.SyncLockHeldException;
import org.quaia.rag.sync.ConfluenceSync;
import org.quaia.rag.sync.JiraSync;
import org.quaia.rag.sync.SharePointSync;
import org.quaia.rag.sync.SourceSync;
import org.quaia.rag.sync.SyncRun;
import org.quaia.rag.sync.TestCaseSync;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Help;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

import java.util.function.Supplier;

import static org.quaia.core.utils.JsonMappers.toJson;

/**
 * The command-line runner of the sync job: runs one sync of one scope to completion and reports the outcome by its exit code, 0 for a
 * clean run, 2 for one with item failures or invalid arguments, 3 for a lost lock and 1 for any other failure.
 */
@Singleton
@Command(name = "cli", description = "Run one RAG sync for one scope to completion.")
public class RagSyncCli {
    private static final int FAILED = 1;
    private static final int LOCK_LOST = 3;
    private static final String LOCK_TOKEN_DESCRIPTION = "Holder token issued by the orchestrator, if any.";

    private final SyncRun syncRun;
    private final JiraSync jiraSync;
    private final TestCaseSync testCaseSync;
    private final ConfluenceSync confluenceSync;
    private final SharePointSync sharePointSync;
    private final EgressWait egressWait;
    @Option(names = {"-h", "--help"}, usageHelp = true, scope = ScopeType.INHERIT, description = "Show this help message and exit.")
    private boolean isHelpRequested;
    @Spec
    private CommandSpec spec;

    @Inject
    public RagSyncCli(@NotNull SyncRun syncRun, @NotNull JiraSync jiraSync, @NotNull TestCaseSync testCaseSync,
                      @NotNull ConfluenceSync confluenceSync, @NotNull SharePointSync sharePointSync, @NotNull EgressWait egressWait) {
        this.syncRun = syncRun;
        this.jiraSync = jiraSync;
        this.testCaseSync = testCaseSync;
        this.confluenceSync = confluenceSync;
        this.sharePointSync = sharePointSync;
        this.egressWait = egressWait;
    }

    static void main(String[] args) {
        int exitCode;
        try (var scope = BeanScope.builder().build()) {
            exitCode = commandLineOf(scope.get(RagSyncCli.class)).execute(args);
        }
        System.exit(exitCode);
    }

    /** The command line of the runner, which writes its usage and errors as plain text, since a job's output is a log, not a terminal. */
    static @NotNull CommandLine commandLineOf(@NotNull RagSyncCli cli) {
        return new CommandLine(cli).setColorScheme(Help.defaultColorScheme(Help.Ansi.OFF));
    }

    @Command(name = "jira", description = "Sync a Jira project's issues into the RAG vector DB.")
    int jira(@Option(names = "--project-key", required = true, description = "The Jira project key to synchronize.") String projectKey,
             @Option(names = "--lock-token", description = LOCK_TOKEN_DESCRIPTION) @Nullable String lockToken) {
        return runSync(jiraSync, () -> new JiraSyncRequest(projectKey), lockToken);
    }

    @Command(name = "sharepoint", description = "Sync a SharePoint drive (or one folder of it) into the documents collection.")
    int sharepoint(@Option(names = "--drive-id", required = true, description = "The drive ID to synchronize.") String driveId,
                   @Option(names = "--folder-path", description = "Restrict the sync to one folder's descendants.")
                   @Nullable String folderPath,
                   @Option(names = "--attachment-name-pattern", description = "Regex filtering file names.") @Nullable String namePattern,
                   @Option(names = "--lock-token", description = LOCK_TOKEN_DESCRIPTION) @Nullable String lockToken) {
        return runSync(sharePointSync, () -> new SharePointSyncRequest(driveId, folderPath, namePattern), lockToken);
    }

    @Command(name = "test_cases", description = "Full-resync the test cases of a project into the RAG vector DB.")
    int testCases(@Option(names = "--project-key", required = true, description = "The Jira project key to synchronize.")
                  String projectKey,
                  @Option(names = "--lock-token", description = LOCK_TOKEN_DESCRIPTION) @Nullable String lockToken) {
        return runSync(testCaseSync, () -> new JiraSyncRequest(projectKey), lockToken);
    }

    @Command(name = "confluence", description = "Sync a Confluence space into the documents collection.")
    int confluence(@Option(names = "--space-key", required = true, description = "The Confluence space key (may start with '~').")
                   String spaceKey,
                   @Option(names = "--page-id", description = "Restrict the sync to one page of the space.") @Nullable Long pageId,
                   @Option(names = "--attachment-name-pattern", description = "Regex filtering attachment file names.")
                   @Nullable String attachmentNamePattern,
                   @Option(names = "--skip-page-body", description = "Ingest attachments only.") boolean skipPageBody,
                   @Option(names = "--lock-token", description = LOCK_TOKEN_DESCRIPTION) @Nullable String lockToken) {
        return runSync(confluenceSync, () -> new ConfluenceSyncRequest(spaceKey, pageId, attachmentNamePattern, skipPageBody), lockToken);
    }

    private <R extends SyncRequest> int runSync(SourceSync<R> sync, Supplier<R> requestOfArguments, @Nullable String lockToken) {
        var subcommand = spec.commandLine().getParseResult().subcommand().commandSpec().commandLine();
        var request = validated(subcommand, requestOfArguments);
        var commandLine = spec.commandLine();
        try {
            egressWait.awaitSource(sync.source());
            var result = syncRun.run(sync, request, lockToken);
            var source = subcommand.getCommandName();
            commandLine.getOut().println("Sync of %s scope %s completed: %s".formatted(source, request.scopeId(), toJson(result)));
            return SyncRun.exitCode(result);
        } catch (LockLostException e) {
            commandLine.getErr().println("Lock lost: %s".formatted(e.getMessage()));
            return LOCK_LOST;
        } catch (SyncLockHeldException e) {
            commandLine.getErr().println("Sync not started: %s".formatted(e.getMessage()));
            return FAILED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            commandLine.getErr().println("Sync not started: interrupted while waiting for the source");
            return FAILED;
        } catch (RuntimeException | Error e) {
            e.printStackTrace(commandLine.getErr());
            return FAILED;
        }
    }

    private static <R extends SyncRequest> R validated(CommandLine subcommand, Supplier<R> requestOfArguments) {
        try {
            return requestOfArguments.get();
        } catch (IllegalArgumentException e) {
            throw new ParameterException(subcommand, e.getMessage(), e);
        }
    }
}
