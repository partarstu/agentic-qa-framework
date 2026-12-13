// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.google.common.base.Throwables;
import io.javalin.http.HttpStatus;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;

import java.time.Instant;
import java.util.UUID;

/** Logs an error of the orchestrator and records it in the error history the dashboard shows. */
@Singleton
public final class ErrorRecorder {
    private static final Logger LOG = LoggerFactory.getLogger(ErrorRecorder.class);
    private static final int TRACEBACK_SNIPPET_LENGTH = 500;

    private final ErrorHistory history;

    @Inject
    public ErrorRecorder(@NotNull ErrorHistory history) {
        this.history = history;
    }

    /** Logs the error at ERROR with its cause and records it with the task and the agent it concerns. */
    public void record(@NotNull String message, @Nullable String taskId, @Nullable String agentId, @Nullable Throwable cause) {
        LOG.error(message, cause);
        history.add(new ErrorRecord(UUID.randomUUID().toString(), Instant.now(), message, taskId, agentId, snippetOf(cause)));
    }

    /** Records the error as {@link #record} does and returns the failure that answers the request with the status and the message. */
    public @NotNull HttpFailure fail(@NotNull HttpStatus status, @NotNull String message, @Nullable String taskId,
                                             @Nullable String agentId, @Nullable Throwable cause) {
        record(message, taskId, agentId, cause);
        return new HttpFailure(status, message, cause);
    }

    // A Java stack trace starts with the failure and the frames nearest to it, which is the part the dashboard shows.
    private static @Nullable String snippetOf(@Nullable Throwable cause) {
        if (cause == null) {
            return null;
        }
        var stackTrace = Throwables.getStackTraceAsString(cause);
        var characters = stackTrace.codePointCount(0, stackTrace.length());
        return characters <= TRACEBACK_SNIPPET_LENGTH
                ? stackTrace
                : stackTrace.substring(0, stackTrace.offsetByCodePoints(0, TRACEBACK_SNIPPET_LENGTH));
    }
}
