// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import org.jetbrains.annotations.NotNull;
import org.quaia.dto.panel.prompt.PromptActionMessages.ProcedureHit;
import org.quaia.dto.panel.prompt.PromptActionMessages.ProcedureHits;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.knowledge_graph.service.KnowledgeService.ScoredProcedure;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.quaia.knowledge_graph.ProcedureSelectionRules.visibleResults;
import static org.quaia.panel.PromptInput.MAX_QUERY_LENGTH;
import static org.quaia.panel.PromptInput.text;

/** Searches the procedures one prompt offers and remembers every hit, so an answer can only pick a procedure it was shown. */
final class ProcedureBrowser {
    private final KnowledgeService knowledgeService;
    private final Map<UUID, Procedure> offered = new ConcurrentHashMap<>();

    ProcedureBrowser(@NotNull KnowledgeService knowledgeService) {
        this.knowledgeService = knowledgeService;
    }

    /**
     * The procedures the search may show: none of {@code excludedIds}, prerequisites scored by {@code effectNodeIds}, re-ranked by
     * {@code recentParentIds} and, unless all types are asked for, only of the type of the item they are looked up for.
     */
    record SearchScope(Set<UUID> excludedIds, Set<UUID> effectNodeIds, Set<UUID> recentParentIds, boolean precondition) {
    }

    @NotNull ProcedureHits search(String query, boolean showAllTypes, @NotNull SearchScope scope) {
        var text = text(query, MAX_QUERY_LENGTH, "The search text").trim();
        if (text.isEmpty()) {
            return new ProcedureHits(List.of());
        }
        var found = knowledgeService.findTopRankedWithScores(text, scope.effectNodeIds(), scope.recentParentIds());
        var visible = visibleResults(found, scope.excludedIds(), scope.precondition(), showAllTypes);
        visible.forEach(scored -> offered.put(scored.procedure().id(), scored.procedure()));
        return new ProcedureHits(visible.stream().map(ProcedureBrowser::hitOf).toList());
    }

    @NotNull Optional<Procedure> offered(@NotNull UUID procedureId) {
        return Optional.ofNullable(offered.get(procedureId));
    }

    private static ProcedureHit hitOf(ScoredProcedure scored) {
        var procedure = scored.procedure();
        return new ProcedureHit(procedure.id(), procedure.description(), procedure.isAtomic(), procedure.isPrecondition(),
                scored.satisfied(), scored.totalPrereqs());
    }
}
