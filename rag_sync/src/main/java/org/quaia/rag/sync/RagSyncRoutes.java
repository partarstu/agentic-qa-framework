// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import io.javalin.Javalin;
import io.javalin.http.ContentType;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.InboundCredentialCheck.Refusal;
import org.quaia.core.JavalinAppFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.sync.SyncLockStore.SyncLockHeldException;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.sync.SourceSync.SyncResult;

import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.quaia.core.InboundCredentialCheck.internalServiceKey;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.core.JavalinAppFactory.serveHealth;
import static org.quaia.core.dto.SyncSource.CONFLUENCE;
import static org.quaia.core.dto.SyncSource.JIRA;
import static org.quaia.core.dto.SyncSource.SHAREPOINT;
import static org.quaia.core.dto.SyncSource.TEST_CASES;
import static org.quaia.core.utils.JsonMappers.toJson;

/**
 * The HTTP routes of the local sync service: its health check and one route per source that runs the sync inline and answers with its
 * result, guarded by the internal-service key.
 */
@Singleton
public class RagSyncRoutes {
    private static final Logger LOG = LoggerFactory.getLogger(RagSyncRoutes.class);

    private final RagSyncConfig config;
    private final SyncRun syncRun;
    private final JiraSync jiraSync;
    private final TestCaseSync testCaseSync;
    private final ConfluenceSync confluenceSync;
    private final SharePointSync sharePointSync;

    @Inject
    public RagSyncRoutes(@NotNull RagSyncConfig config, @NotNull SyncRun syncRun, @NotNull JiraSync jiraSync,
                         @NotNull TestCaseSync testCaseSync, @NotNull ConfluenceSync confluenceSync,
                         @NotNull SharePointSync sharePointSync) {
        this.config = config;
        this.syncRun = syncRun;
        this.jiraSync = jiraSync;
        this.testCaseSync = testCaseSync;
        this.confluenceSync = confluenceSync;
        this.sharePointSync = sharePointSync;
    }

    private record LockedRequest(@Nullable String lockToken) {
    }

    private record SyncAnswer(@NotNull String message, @NotNull SyncResult details) {
    }

    /** Starts the service on the host and port; it serves until the JVM stops. */
    public @NotNull Javalin start(@NotNull String host, int port) {
        var credentialCheck = internalServiceKey(config, new Refusal(SERVICE_UNAVAILABLE, "INTERNAL_SERVICE_API_KEY is not configured."));
        var app = JavalinAppFactory.create(RagSyncRoutes::failureDetail, javalin -> {
            serveHealth(javalin);
            javalin.routes.before("/sync/*", credentialCheck);
            javalin.routes.post(syncPath(JIRA), syncRoute(JIRA, "Jira", JiraSyncRequest.class, jiraSync));
            javalin.routes.post(syncPath(TEST_CASES), syncRoute(TEST_CASES, "Test-case", JiraSyncRequest.class, testCaseSync));
            javalin.routes.post(syncPath(SHAREPOINT), syncRoute(SHAREPOINT, "SharePoint", SharePointSyncRequest.class, sharePointSync));
            javalin.routes.post(syncPath(CONFLUENCE), syncRoute(CONFLUENCE, "Confluence", ConfluenceSyncRequest.class, confluenceSync));
        }).start(host, port);
        LOG.info("RAG sync local service started on {}:{}", host, port);
        return app;
    }

    private static String syncPath(SyncSource source) {
        return "/sync/%s".formatted(source.value());
    }

    private <R extends SyncRequest> Handler syncRoute(SyncSource source, String label, Class<R> requestType, SourceSync<R> sync) {
        return context -> {
            R request;
            String lockToken;
            try {
                request = requestBody(context, requestType);
                lockToken = requestBody(context, LockedRequest.class).lockToken();
            } catch (HttpFailure refusal) {
                LOG.warn("Refused a {} sync request: {}", source.value(), refusal.getMessage());
                throw refusal;
            }
            runSync(context, label, sync, request, lockToken);
        };
    }

    private <R extends SyncRequest> void runSync(Context context, String label, SourceSync<R> sync, R request, @Nullable String lockToken) {
        try {
            var result = syncRun.run(sync, request, lockToken);
            var answer = new SyncAnswer("%s sync %s.".formatted(label, result.status()), result);
            context.contentType(ContentType.JSON).result(toJson(answer));
        } catch (SyncLockHeldException e) {
            throw new HttpFailure(CONFLICT, String.valueOf(e.getMessage()), e);
        }
    }

    // The failure's own message, so that the caller can show why the sync failed.
    private static String failureDetail(Throwable failure) {
        return "%s: %s".formatted(failure.getClass().getSimpleName(), failure.getMessage());
    }
}
