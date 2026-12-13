// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.repository;

import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.quaia.knowledge_graph.model.node.PhraseEmbedding;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.UiElement;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.quaia.knowledge_graph.model.node.IEntity.Embeddable.PROP_EMBEDDING;
import static org.quaia.knowledge_graph.model.node.IEntity.PROP_ID;

/**
 * Reads the texts the graph's vectors were computed from and replaces those vectors, for a switch of the embedding model.
 */
@Singleton
public class GraphReembeddingRepository {
    private final Neo4jRepositorySupport repositorySupport;
    private final Map<EmbeddedNodeKind, String> findTextsCypher = new EnumMap<>(EmbeddedNodeKind.class);
    private final Map<EmbeddedNodeKind, String> updateEmbeddingsCypher = new EnumMap<>(EmbeddedNodeKind.class);
    private final String deleteSatisfiesEdgesCypher;
    private final String findProceduresWithEffectsCypher;

    public GraphReembeddingRepository(@NotNull Neo4jRepositorySupport repositorySupport) {
        this.repositorySupport = repositorySupport;
        for (var kind : EmbeddedNodeKind.values()) {
            findTextsCypher.put(kind, repositorySupport.cypher("MATCH (n:%s) WHERE n.%s IS NOT NULL RETURN n.${PROP_ID} AS id, n.%s AS text"
                    .formatted(kind.label, kind.textProperty, kind.textProperty)));
            updateEmbeddingsCypher.put(kind, repositorySupport.cypher(
                    "UNWIND $rows AS row MATCH (n:%s {${PROP_ID}: row.id}) SET n.${PROP_EMBEDDING} = row.embedding".formatted(kind.label)));
        }
        this.deleteSatisfiesEdgesCypher = repositorySupport.cypher("MATCH ()-[r:${REL_SATISFIES}]->() DELETE r");
        this.findProceduresWithEffectsCypher = repositorySupport.cypher(
                "MATCH (p:${LABEL_PROCEDURE})-[:${REL_HAS_EFFECT}]->(:${LABEL_PHRASE_EMBEDDING}) RETURN DISTINCT p.${PROP_ID} AS id");
    }

    public @NotNull List<NodeText> findTexts(@NotNull EmbeddedNodeKind kind) {
        return repositorySupport.executeSingleReadQuery(findTextsCypher.get(kind)).stream()
                .map(record -> new NodeText(record.get("id").asString(), record.get("text").asString()))
                .toList();
    }

    /** Replaces the vectors of the given nodes, the n-th vector belonging to the n-th node. */
    public void updateEmbeddings(@NotNull EmbeddedNodeKind kind, @NotNull List<NodeText> nodes, @NotNull List<float[]> embeddings) {
        var rows = new ArrayList<Map<String, Object>>(nodes.size());
        for (int index = 0; index < nodes.size(); index++) {
            rows.add(Map.of(PROP_ID, nodes.get(index).id(), PROP_EMBEDDING, embeddings.get(index)));
        }
        repositorySupport.executeSingleWriteQuery(updateEmbeddingsCypher.get(kind), Map.of("rows", rows));
    }

    public void deleteAllSatisfiesEdges() {
        repositorySupport.executeSingleWriteQuery(deleteSatisfiesEdgesCypher);
    }

    public @NotNull List<UUID> findProceduresWithEffects() {
        return repositorySupport.executeSingleReadQuery(findProceduresWithEffectsCypher).stream()
                .map(record -> UUID.fromString(record.get("id").asString()))
                .toList();
    }

    /** The nodes that carry a vector, with the property holding the text it is computed from. */
    public enum EmbeddedNodeKind {
        PROCEDURE(Procedure.LABEL, Procedure.PROP_DESCRIPTION),
        PHRASE(PhraseEmbedding.LABEL, PhraseEmbedding.PROP_PHRASE),
        UI_ELEMENT(UiElement.LABEL, UiElement.PROP_NAME);

        private final String label;
        private final String textProperty;

        EmbeddedNodeKind(String label, String textProperty) {
            this.label = label;
            this.textProperty = textProperty;
        }
    }

    public record NodeText(@NotNull String id, @NotNull String text) {
    }
}
