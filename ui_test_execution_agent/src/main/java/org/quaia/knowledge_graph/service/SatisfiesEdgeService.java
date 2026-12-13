// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.quaia.config.scopes.UiAgentRequestScope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.edge.SatisfiesEdge;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.repository.PhraseEmbeddingRepository;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository.EmbeddedPhrase;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@UiAgentRequestScope
public class SatisfiesEdgeService {
    private static final Logger LOG = LoggerFactory.getLogger(SatisfiesEdgeService.class);
    private static final int SATISFIES_TOP_N = 50;

    private final SatisfiesEdgeRepository satisfiesEdgeRepository;
    private final PhraseEmbeddingRepository phraseEmbeddingRepository;
    private final EmbeddingService embeddingService;
    private final UiTestAgentConfig config;

    public SatisfiesEdgeService(SatisfiesEdgeRepository satisfiesEdgeRepository, PhraseEmbeddingRepository phraseEmbeddingRepository,
                                EmbeddingService embeddingService, UiTestAgentConfig config) {
        this.satisfiesEdgeRepository = satisfiesEdgeRepository;
        this.phraseEmbeddingRepository = phraseEmbeddingRepository;
        this.embeddingService = embeddingService;
        this.config = config;
    }

    /**
     * Persists the SATISFIES edges of the executed procedure in both directions, matched through the Neo4j vector index: from its
     * effects to the prerequisites of other procedures, and from the effects of other procedures to its own prerequisites, so a
     * procedure taught after the one that enables it is linked as soon as it runs. Only the highest-scoring edge per producer,
     * consumer and prerequisite is kept.
     */
    public void persistSatisfiesEdges(UUID executedProcedureId) {
        try {
            double threshold = config.getSatisfiesSimilarityThreshold();
            var asProducer = phraseEmbeddingRepository.findPrerequisitesSatisfiedByProducer(executedProcedureId, threshold, SATISFIES_TOP_N)
                    .stream()
                    .map(match -> new SatisfiesEdge(executedProcedureId, match.consumerId(), match.score(), match.effectPhrase(),
                            match.prerequisitePhrase(), match.prereqNodeId()));
            var asConsumer = phraseEmbeddingRepository.findEffectsSatisfyingConsumer(executedProcedureId, threshold, SATISFIES_TOP_N)
                    .stream()
                    .map(match -> new SatisfiesEdge(match.producerId(), executedProcedureId, match.score(), match.effectPhrase(),
                            match.prerequisitePhrase(), match.prereqNodeId()));
            Map<String, SatisfiesEdge> merged = new HashMap<>();
            Stream.concat(asProducer, asConsumer).forEach(edge -> merged.merge(
                    "%s:%s:%s".formatted(edge.producerId(), edge.consumerId(), edge.prerequisiteNodeId()), edge,
                    (e1, e2) -> e1.score() >= e2.score() ? e1 : e2));
            if (merged.isEmpty()) {
                LOG.debug("No SATISFIES edges matched for procedure {} (threshold={})", executedProcedureId, threshold);
                return;
            }
            LOG.debug("Persisting {} SATISFIES edge(s) for procedure {}", merged.size(), executedProcedureId);
            satisfiesEdgeRepository.persistSatisfiesEdges(new ArrayList<>(merged.values()));
        } catch (Exception e) {
            LOG.error("Failed to persist SATISFIES edges for procedure: {}", executedProcedureId, e);
        }
    }

    /**
     * Returns the prerequisite phrases of the given atomic step that are not yet satisfied by
     * a current-run effect node that is semantically similar.
     * Logs the best similarity score found per unmet prerequisite to aid diagnosis.
     */
    public List<SatisfiesEdgeRepository.UnsatisfiedPrerequisite> findUnsatisfiedPrerequisites(UUID atomicStepId, Set<UUID> effectNodeIds) {
        double threshold = config.getSatisfiesSimilarityThreshold();
        var unmet = satisfiesEdgeRepository.findUnsatisfiedPrerequisites(atomicStepId, effectNodeIds, threshold);
        unmet.forEach(p -> LOG.debug(
                "Unmet prerequisite '{}': best effect similarity score = {} for effect '{}' (threshold = {})",
                p.phrase(), p.bestScore(), p.bestEffectPhrase(), threshold));
        return unmet;
    }

    /**
     * Returns the prerequisites which none of the effects satisfies, embedded like stored phrases and scored with the threshold that
     * decides in a run whether an atomic step's prerequisites hold, so that a procedure is checked before it is saved.
     */
    public List<SatisfiesEdgeRepository.UnsatisfiedPrerequisite> findUnmetPrerequisites(List<String> prerequisites, List<String> effects) {
        if (prerequisites.isEmpty()) {
            return List.of();
        }
        var phrases = Stream.concat(prerequisites.stream(), effects.stream()).toList();
        var embeddings = embeddingService.embedBatch(phrases);
        var embeddedPhrases = IntStream.range(0, phrases.size())
                .mapToObj(index -> new EmbeddedPhrase(phrases.get(index), embeddings.get(index).vectorAsList()))
                .toList();
        var unmet = satisfiesEdgeRepository.findUnmetPrerequisitePhrases(embeddedPhrases.subList(0, prerequisites.size()),
                embeddedPhrases.subList(prerequisites.size(), phrases.size()), config.getSatisfiesSimilarityThreshold());
        LOG.info("{} of {} prerequisite(s) are not met by {} effect(s)", unmet.size(), prerequisites.size(), effects.size());
        return unmet;
    }

    /** Returns the ids of the given current effect nodes that the procedure's negated effects semantically match. */
    public Set<UUID> findNegatedEffectNodeIds(Procedure procedure, Set<UUID> effectNodeIds) {
        if (procedure.negatedEffects().isEmpty() || effectNodeIds.isEmpty()) {
            return Set.of();
        }
        var negated = phraseEmbeddingRepository.findEffectNodesNegatedBy(procedure.id(), effectNodeIds,
                config.getSatisfiesSimilarityThreshold());
        LOG.debug("Procedure {} negates {} of {} current effect(s)", procedure.id(), negated.size(), effectNodeIds.size());
        return negated;
    }

    public boolean hasSatisfiesEdges() {
        return satisfiesEdgeRepository.hasSatisfiesEdges();
    }

    public List<SatisfiesEdgeRepository.OrderingConflict> findOrderingConflicts(List<UUID> orderedProcedureIds, Map<UUID, Integer> indexMap) {
        return satisfiesEdgeRepository.findOrderingConflicts(orderedProcedureIds, indexMap);
    }
}
