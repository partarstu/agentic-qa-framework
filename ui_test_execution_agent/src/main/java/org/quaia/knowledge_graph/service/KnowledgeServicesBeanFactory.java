// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.knowledge_graph.model.node.UiElement.ElementLocationHistory;
import org.quaia.knowledge_graph.repository.ProcedureRepository;
import java.util.Optional;
import java.util.UUID;


@UiAgentRequestScope
@Factory
public class KnowledgeServicesBeanFactory {
    private final ProcedureRepository procedureRepository;

    public KnowledgeServicesBeanFactory(ProcedureRepository procedureRepository) {
        this.procedureRepository = procedureRepository;
    }

    @Bean
    public LocationHistoryRecorder locationHistoryRecorder(AsyncExecutionPersistenceService asyncExecutionPersistenceService) {
        return asyncExecutionPersistenceService::updateElementStability;
    }

    @Bean
    public ElementLocationHistoryLookup elementStabilityLookup() {
        return procedureRepository::getElementLocationHistory;
    }

    @FunctionalInterface
    public interface ElementLocationHistoryLookup {
        Optional<ElementLocationHistory> lookup(UUID elementId);
    }

    @FunctionalInterface
    public interface LocationHistoryRecorder {
        void record(UUID elementId, boolean located, long locationTimeMs);
    }
}