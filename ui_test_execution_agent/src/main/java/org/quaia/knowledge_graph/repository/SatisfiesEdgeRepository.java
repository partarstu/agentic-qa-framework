// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.repository;

import jakarta.inject.Singleton;
import org.neo4j.driver.Record;
import org.neo4j.driver.TransactionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.knowledge_graph.model.edge.SatisfiesEdge;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static java.util.Objects.requireNonNull;
import static org.quaia.knowledge_graph.model.edge.SatisfiesEdge.*;
import static org.quaia.knowledge_graph.model.node.IEntity.Embeddable.PROP_EMBEDDING;
import static org.quaia.knowledge_graph.model.node.PhraseEmbedding.PROP_PHRASE;

@Singleton
public class SatisfiesEdgeRepository {
    public SatisfiesEdgeRepository(Neo4jRepositorySupport repositorySupport) {
        this.repositorySupport = repositorySupport;
        this.PERSIST_EDGES = repositorySupport.cypher("""
            UNWIND $edges AS edge
            MATCH (producer:${LABEL_PROCEDURE} {${PROP_ID}: edge.producerId})
            MATCH (consumer:${LABEL_PROCEDURE} {${PROP_ID}: edge.consumerId})
            MERGE (producer)-[r:${REL_SATISFIES} {${PROP_PREREQUISITE_NODE_ID}: edge.prerequisiteNodeId}]->(consumer)
            ON CREATE SET r.${PROP_SCORE} = edge.score, r.${PROP_EFFECT_PHRASE} = edge.effectPhrase,
                          r.${PROP_PREREQUISITE_PHRASE} = edge.prerequisitePhrase,
                          r.${PROP_CREATED_AT} = timestamp(), r.${PROP_LAST_VERIFIED_AT} = timestamp()
            ON MATCH SET r.${PROP_SCORE} = edge.score, r.${PROP_EFFECT_PHRASE} = edge.effectPhrase,
                         r.${PROP_PREREQUISITE_PHRASE} = edge.prerequisitePhrase,
                         r.${PROP_LAST_VERIFIED_AT} = timestamp()
            """);
        this.DELETE_EDGES = repositorySupport.cypher("""
            MATCH (p:${LABEL_PROCEDURE} {${PROP_ID}: $id})-[r:${REL_SATISFIES}]-()
            DELETE r
            """);
        this.REFRESH_EDGE = repositorySupport.cypher("""
            MATCH (producer:${LABEL_PROCEDURE} {${PROP_ID}: $producerId})-[r:${REL_SATISFIES}]->(consumer:${LABEL_PROCEDURE} {${PROP_ID}: $consumerId})
            SET r.${PROP_LAST_VERIFIED_AT} = timestamp()
            """);
        this.FIND_STALE_EDGES = repositorySupport.cypher("""
            MATCH (producer:${LABEL_PROCEDURE})-[r:${REL_SATISFIES}]->(consumer:${LABEL_PROCEDURE})
            WHERE r.${PROP_LAST_VERIFIED_AT} < timestamp() - ($staleDays * 86400000)
            RETURN producer.${PROP_ID} AS producerId, consumer.${PROP_ID} AS consumerId,
                   r.${PROP_SCORE} AS score, r.${PROP_EFFECT_PHRASE} AS effectPhrase,
                   r.${PROP_PREREQUISITE_PHRASE} AS prerequisitePhrase,
                   r.${PROP_PREREQUISITE_NODE_ID} AS prerequisiteNodeId
            """);
        this.HAS_EDGES = repositorySupport.cypher("""
            MATCH ()-[r:${REL_SATISFIES}]->()
            RETURN count(r) > 0 AS hasEdges
            """);
        this.FIND_ORDERING_CONFLICTS = repositorySupport.cypher("""
            UNWIND $ids AS pId
            MATCH (consumer:${LABEL_PROCEDURE} {${PROP_ID}: pId})
            MATCH (producer:${LABEL_PROCEDURE})-[r:${REL_SATISFIES}]->(consumer)
            WHERE producer.${PROP_ID} IN $ids
            RETURN producer.${PROP_ID} AS producerId, consumer.${PROP_ID} AS consumerId
            """);
        // Scores every current effect node instead of querying the vector index, whose nearest neighbours across the whole graph
        // can crowd out the matching effect before the filter to the current effects applies
        this.FIND_UNSATISFIED_PREREQUISITES = repositorySupport.cypher("""
            OPTIONAL MATCH (effNode:${LABEL_PHRASE_EMBEDDING}) WHERE effNode.${PROP_ID} IN $effectNodeIds
            WITH collect(effNode) AS effNodes
            MATCH (consumer:${LABEL_PROCEDURE} {${PROP_ID}: $consumerId})-[:${REL_HAS_PREREQUISITE}]->(prereq:${LABEL_PHRASE_EMBEDDING})
            """ + UNMET_PREREQUISITES_OF_SCORED_EFFECTS);
        this.FIND_UNMET_PREREQUISITE_PHRASES = repositorySupport.cypher("""
            WITH $effects AS effNodes
            UNWIND $prerequisites AS prereq
            """ + UNMET_PREREQUISITES_OF_SCORED_EFFECTS);
    }

    // The scoring of the prerequisites ('prereq') against the effects ('effNodes'), nodes or maps with a phrase and an embedding, which
    // decides in a run whether an atomic step's prerequisites hold
    private static final String UNMET_PREREQUISITES_OF_SCORED_EFFECTS = """
            CALL (prereq, effNodes) {
                UNWIND effNodes AS effNode
                WITH effNode, vector.similarity.cosine(prereq.${PROP_EMBEDDING}, effNode.${PROP_EMBEDDING}) AS score
                WHERE score IS NOT NULL
                WITH effNode, score ORDER BY score DESC
                RETURN max(score) AS bestScore, head(collect(effNode.${PROP_PHRASE})) AS bestEffectPhrase
            }
            WITH prereq, coalesce(bestScore, 0.0) AS bestScore, bestEffectPhrase
            WHERE bestScore < $threshold
            RETURN prereq.${PROP_PHRASE} AS phrase, bestScore, bestEffectPhrase
            """;

    private final Neo4jRepositorySupport repositorySupport;

    private static final Logger LOG = LoggerFactory.getLogger(SatisfiesEdgeRepository.class);

    private final String PERSIST_EDGES;

    private final String DELETE_EDGES;

    private final String REFRESH_EDGE;

    private final String FIND_STALE_EDGES;

    private final String HAS_EDGES;

    private final String FIND_ORDERING_CONFLICTS;

    private final String FIND_UNSATISFIED_PREREQUISITES;

    private final String FIND_UNMET_PREREQUISITE_PHRASES;

    public void persistSatisfiesEdges(List<SatisfiesEdge> edges) {
        if (edges.isEmpty()) {
            return;
        }
        var mappedEdges = edges.stream().map(e -> Map.of(
                "producerId", e.producerId().toString(),
                "consumerId", e.consumerId().toString(),
                PROP_SCORE, e.score(),
                PROP_EFFECT_PHRASE, e.effectPhrase(),
                PROP_PREREQUISITE_PHRASE, e.prerequisitePhrase(),
                PROP_PREREQUISITE_NODE_ID, e.prerequisiteNodeId().toString()
        )).toList();

        repositorySupport.executeSingleWriteQuery(PERSIST_EDGES, Map.of("edges", mappedEdges));
        LOG.debug("Persisted {} SATISFIES edges", edges.size());
    }

    public void deleteSatisfiesEdges(UUID procedureId, TransactionContext tx) {
        requireNonNull(procedureId, "procedureId");
        tx.run(DELETE_EDGES, Map.of("id", procedureId.toString())).consume();
        LOG.debug("Deleted SATISFIES edges for procedure: {}", procedureId);
    }

    public void refreshSatisfiesEdge(UUID producerId, UUID consumerId) {
        requireNonNull(producerId, "producerId");
        requireNonNull(consumerId, "consumerId");
        repositorySupport.executeSingleWriteQuery(REFRESH_EDGE, Map.of(
                "producerId", producerId.toString(),
                "consumerId", consumerId.toString()
        ));
    }

    public List<SatisfiesEdge> findStaleSatisfiesEdges(int staleDays) {
        return repositorySupport.executeSingleReadQuery(FIND_STALE_EDGES, Map.of("staleDays", staleDays))
                .stream()
                .map(r -> {
                    var prereqNodeIdVal = r.get(PROP_PREREQUISITE_NODE_ID);
                    var prereqNodeId = prereqNodeIdVal.isNull() ? null : UUID.fromString(prereqNodeIdVal.asString());
                    return new SatisfiesEdge(
                            UUID.fromString(r.get("producerId").asString()),
                            UUID.fromString(r.get("consumerId").asString()),
                            r.get(PROP_SCORE).asDouble(),
                            r.get(PROP_EFFECT_PHRASE).asString(),
                            r.get(PROP_PREREQUISITE_PHRASE).asString(),
                            prereqNodeId
                    );
                })
                .toList();
    }

    public record UnsatisfiedPrerequisite(String phrase, double bestScore, String bestEffectPhrase) {}

    /** A phrase not stored in the graph, with its embedding. */
    public record EmbeddedPhrase(String phrase, List<Float> embedding) {
        private Map<String, Object> toMap() {
            return Map.of(PROP_PHRASE, phrase, PROP_EMBEDDING, embedding);
        }
    }

    /**
     * Returns the prerequisites of the given consumer procedure that are not yet covered by
     * the accumulated effects via vector similarity, together with the best score found for each.
     */
    public List<UnsatisfiedPrerequisite> findUnsatisfiedPrerequisites(UUID consumerId, Set<UUID> effectNodeIds, double threshold) {
        requireNonNull(consumerId, "consumerId");
        requireNonNull(effectNodeIds, "effectNodeIds");
        var effectIdStrings = effectNodeIds.stream().map(UUID::toString).toList();
        return repositorySupport.executeSingleReadQuery(FIND_UNSATISFIED_PREREQUISITES, Map.of(
                "consumerId", consumerId.toString(),
                "effectNodeIds", effectIdStrings,
                "threshold", threshold
        )).stream()
                .map(SatisfiesEdgeRepository::unsatisfiedPrerequisiteOf)
                .toList();
    }

    /** Returns the prerequisite phrases which none of the effect phrases covers, scored like the prerequisites of a stored procedure. */
    public List<UnsatisfiedPrerequisite> findUnmetPrerequisitePhrases(List<EmbeddedPhrase> prerequisites, List<EmbeddedPhrase> effects,
                                                                      double threshold) {
        return repositorySupport.executeSingleReadQuery(FIND_UNMET_PREREQUISITE_PHRASES, Map.of(
                "prerequisites", prerequisites.stream().map(EmbeddedPhrase::toMap).toList(),
                "effects", effects.stream().map(EmbeddedPhrase::toMap).toList(),
                "threshold", threshold
        )).stream()
                .map(SatisfiesEdgeRepository::unsatisfiedPrerequisiteOf)
                .toList();
    }

    private static UnsatisfiedPrerequisite unsatisfiedPrerequisiteOf(Record record) {
        return new UnsatisfiedPrerequisite(record.get("phrase").asString(), record.get("bestScore").asDouble(),
                record.get("bestEffectPhrase").isNull() ? null : record.get("bestEffectPhrase").asString());
    }

    public boolean hasSatisfiesEdges() {
        var records = repositorySupport.executeSingleReadQuery(HAS_EDGES);
        return !records.isEmpty() && records.getFirst().get("hasEdges").asBoolean();
    }

    public record OrderingConflict(UUID producerId, UUID consumerId) {}

    public List<OrderingConflict> findOrderingConflicts(List<UUID> orderedProcedureIds, Map<UUID, Integer> indexMap) {
        var idsAsStrings = orderedProcedureIds.stream().map(UUID::toString).toList();
        return repositorySupport.executeSingleReadQuery(FIND_ORDERING_CONFLICTS, Map.of("ids", idsAsStrings))
                .stream()
                .map(r -> new OrderingConflict(
                        UUID.fromString(r.get("producerId").asString()),
                        UUID.fromString(r.get("consumerId").asString())))
                .filter(c -> indexMap.get(c.producerId()) > indexMap.get(c.consumerId()))
                .toList();
    }
}
