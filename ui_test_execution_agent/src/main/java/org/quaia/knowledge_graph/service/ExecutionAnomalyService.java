// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.neo4j.driver.exceptions.Neo4jException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly.Kind;
import org.quaia.knowledge_graph.repository.ExecutionAnomalyRepository;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;

import java.time.Instant;
import java.util.UUID;

/** Records the execution anomalies of the current run, attributed to the test case bound at its start. */
@UiAgentRequestScope
public class ExecutionAnomalyService {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionAnomalyService.class);
    // Details come from tool errors and model output, so they are capped before they are stored
    private static final int MAX_DETAILS_LENGTH = 500;

    private final ExecutionAnomalyRepository repository;
    private final UiTestAgentConfig config;
    private volatile @Nullable String testCaseName;

    public ExecutionAnomalyService(ExecutionAnomalyRepository repository, UiTestAgentConfig config) {
        this.repository = repository;
        this.config = config;
    }

    public void bindTestCase(@NotNull String testCaseName) {
        this.testCaseName = testCaseName;
    }

    public void record(@NotNull Kind kind, @NotNull UUID subjectId, @NotNull String details) {
        if (!config.isAnomalyRecordingEnabled()) {
            return;
        }
        var anomaly = new ExecutionAnomaly(UUID.randomUUID(), kind, subjectId, Instant.now(), testCaseName,
                details.substring(0, Math.min(details.length(), MAX_DETAILS_LENGTH)), config.getExecutionMode().name());
        try {
            repository.persist(anomaly);
        } catch (DatabaseConnectionException | Neo4jException e) {
            // An anomaly is diagnostic data, so failing to store it must never replace the outcome of the step that caused it
            LOG.error("Could not record {} anomaly for {} in test case '{}'", kind, subjectId, testCaseName, e);
            return;
        }
        LOG.info("Recorded {} anomaly for {} in test case '{}'", kind, subjectId, testCaseName);
    }
}
