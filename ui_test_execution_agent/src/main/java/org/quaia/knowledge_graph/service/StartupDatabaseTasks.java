// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;

/**
 * Runs the knowledge graph maintenance done at startup so that an unreachable Neo4j skips it instead of stopping the agent,
 * which then starts and connects on its first database operation.
 */
final class StartupDatabaseTasks {
    private static final Logger LOG = LoggerFactory.getLogger(StartupDatabaseTasks.class);

    private StartupDatabaseTasks() {
    }

    static void runUnlessDatabaseUnreachable(@NotNull String taskName, @NotNull Runnable task) {
        try {
            task.run();
        } catch (DatabaseConnectionException e) {
            LOG.warn("Neo4j is not reachable at startup, so the {} is skipped and runs again on the next start: {}", taskName,
                    e.getMessage());
        }
    }
}
