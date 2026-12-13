// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import jakarta.inject.Singleton;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.node.FailureContext;
import org.quaia.knowledge_graph.repository.FailureContextRepository;

import java.util.List;
import java.util.UUID;

import static java.util.Objects.requireNonNull;

@Singleton
public class FailureContextService {
    private static final Logger LOG = LoggerFactory.getLogger(FailureContextService.class);

    private final FailureContextRepository failureContextRepository;
    private final UiTestAgentConfig config;

    public FailureContextService(FailureContextRepository failureContextRepository, UiTestAgentConfig config) {
        this.failureContextRepository = requireNonNull(failureContextRepository, "failureContextRepository");
        this.config = config;
    }

    public void captureFailureContext(UUID procedureId, FailureContext failureContext) {
        if (!config.isLocationHistoryAndFailureHintsCollectionEnabled()) {
            return;
        }
        failureContextRepository.persistFailureContext(procedureId, failureContext);
        LOG.info("Captured failure context for procedure '{}': [{}] {}", 
                procedureId, failureContext.category(), failureContext.symptom());
    }

    public List<String> findFailureHints(UUID procedureId) {
        var hints = failureContextRepository.findFailureContexts(procedureId, config.getFailureHintsMaxCount()).stream()
                .map(fc -> "[%s] %s -> %s".formatted(fc.category().name(), fc.symptom(), fc.resolution()))
                .toList();
        LOG.debug("Found {} failure hint(s) for procedure '{}'", hints.size(), procedureId);
        return hints;
    }

    public void expireStaleHints() {
        int staleDays = config.getFailureHintsStaleDays();
        int expired = failureContextRepository.expireStale(staleDays);
        int deleted = failureContextRepository.deleteLongExpired(staleDays);
        LOG.info("Failure hint expiry: expired {} hint(s) without recurrence in {} days, deleted {} hint(s) expired longer than that",
                expired, staleDays, deleted);
    }

    public void cleanupOrphanedFailureContexts() {
        LOG.debug("Cleaning up orphaned FailureContext nodes");
        failureContextRepository.deleteOrphanedFailureContexts();
    }
}