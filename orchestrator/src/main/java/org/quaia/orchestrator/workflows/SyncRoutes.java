// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.ErrorBody;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.workflows.RagSyncTrigger.JobStarted;
import org.quaia.orchestrator.workflows.RagSyncTrigger.ServiceAnswered;
import org.quaia.orchestrator.workflows.RagSyncTrigger.SyncStart;


import static io.javalin.http.HttpStatus.ACCEPTED;
import static org.quaia.core.JavalinAppFactory.requestBody;

/** The routes that start the RAG sync of a Jira project, its test cases, a SharePoint drive or a Confluence space. */
@Singleton
final class SyncRoutes implements RouteGroup {
    private static final Logger LOG = LoggerFactory.getLogger(SyncRoutes.class);
    private static final String JOB_STARTED_MESSAGE = "RAG sync started.";
    private static final int FIRST_REFUSAL_STATUS = 400;

    private final RagSyncTrigger trigger;

    private record JobStartAnswer(@NotNull String message, @Nullable String execution) {
    }

    @Inject
    SyncRoutes(@NotNull RagSyncTrigger trigger) {
        this.trigger = trigger;
    }

    @Override
    public void register(@NotNull JavalinConfig config) {
        config.routes.post("/update-test-case-db", context -> {
            var request = requestBody(context, JiraSyncRequest.class);
            LOG.info("Triggering test-case RAG sync for project {}", request.projectKey());
            answer(context, trigger.trigger(SyncSource.TEST_CASES, request));
        });
        config.routes.post("/update-jira-db", context -> {
            var request = requestBody(context, JiraSyncRequest.class);
            LOG.info("Triggering RAG sync for Jira project {}", request.projectKey());
            answer(context, trigger.trigger(SyncSource.JIRA, request));
        });
        config.routes.post("/update-sharepoint-db", context ->
                answer(context, trigger.trigger(SyncSource.SHAREPOINT, requestBody(context, SharePointSyncRequest.class))));
        config.routes.post("/update-confluence-db", context ->
                answer(context, trigger.trigger(SyncSource.CONFLUENCE, requestBody(context, ConfluenceSyncRequest.class))));
    }

    // A refusal of the local sync service reaches the caller with its status, never as a completed sync.
    private static void answer(Context context, SyncStart start) {
        switch (start) {
            case JobStarted(var execution) -> context.status(ACCEPTED).json(new JobStartAnswer(JOB_STARTED_MESSAGE, execution));
            case ServiceAnswered(var status, _) when status == ACCEPTED.getCode() ->
                    context.status(ACCEPTED).json(new JobStartAnswer(JOB_STARTED_MESSAGE, null));
            case ServiceAnswered(var status, var body) when status >= FIRST_REFUSAL_STATUS ->
                    context.status(status).json(new ErrorBody(body));
            case ServiceAnswered(var status, var body) -> context.status(status).json(body);
        }
    }
}
