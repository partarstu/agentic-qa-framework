// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.quaia.knowledge_graph.service.*;
import org.quaia.knowledge_graph.model.node.UiElement.ElementLocationHistory;
import org.quaia.knowledge_graph.service.KnowledgeServicesBeanFactory.LocationHistoryRecorder;
import org.quaia.knowledge_graph.service.ProcedureUsageByTestCaseTrackingService;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

public record KnowledgeServices(
        KnowledgeService mainKnowledgeService,
        KnowledgeIngestionService ingestionService,
        SatisfiesEdgeService satisfiesEdgeService,
        ProcedureUsageByTestCaseTrackingService procedureUsageByTestCaseTrackingService,
        FailureContextService failureContextService,
        LocationHistoryRecorder locationHistoryRecorder,
        Function<UUID, Optional<ElementLocationHistory>> stabilityLookup) {
}
