// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.time.Duration;

/**
 * @param jobTaskTimeout the longest a run of the RAG sync job may take
 * @param lockTtl        how long a RAG sync scope lock lives without being renewed
 * @param startAllowance how long a started but unconfirmed RAG sync run keeps its scope lock before another request may take it over
 */
public record RagSyncSettings(@NotNull Duration jobTaskTimeout, @NotNull Duration lockTtl, @NotNull Duration startAllowance) {
    private static final int LOCK_TTL_MARGIN_SECONDS = 300;

    public static @NotNull RagSyncSettings load(@NotNull ConfigSource source) {
        int jobTaskTimeoutSeconds = source.loadPropertyAsInteger("rag.sync.job.task.timeout.seconds",
                "RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", false).value();
        // The lock outlives the longest run by a margin, so a live run never loses it and a crashed one frees the scope afterwards.
        int lockTtlSeconds = source.getPropertyKeepingBlank("rag.sync.lock.ttl.seconds", "RAG_SYNC_LOCK_TTL_SECONDS")
                .map(value -> ConfigSource.parseNumber("rag.sync.lock.ttl.seconds", value, Integer::parseInt))
                .orElse(jobTaskTimeoutSeconds + LOCK_TTL_MARGIN_SECONDS);
        int startAllowanceSeconds = source.loadPropertyAsInteger("rag.sync.start.allowance.seconds",
                "RAG_SYNC_START_ALLOWANCE_SECONDS", false).value();
        return new RagSyncSettings(Duration.ofSeconds(jobTaskTimeoutSeconds), Duration.ofSeconds(lockTtlSeconds),
                Duration.ofSeconds(startAllowanceSeconds));
    }
}
