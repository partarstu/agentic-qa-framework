// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.neo4j.driver.Record;
import org.neo4j.driver.Values;
import org.quaia.knowledge_graph.repository.GraphReembeddingRepository.NodeText;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.knowledge_graph.repository.GraphReembeddingRepository.EmbeddedNodeKind.PHRASE;
import static org.quaia.knowledge_graph.repository.GraphReembeddingRepository.EmbeddedNodeKind.PROCEDURE;
import static org.quaia.knowledge_graph.repository.GraphReembeddingRepository.EmbeddedNodeKind.UI_ELEMENT;

@ExtendWith(MockitoExtension.class)
class GraphReembeddingRepositoryTest {

    @Mock
    private Neo4jRepositorySupport repositorySupport;

    private GraphReembeddingRepository repository;

    @BeforeEach
    void setUp() {
        lenient().when(repositorySupport.cypher(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        repository = new GraphReembeddingRepository(repositorySupport);
    }

    @Test
    void findTexts_shouldReadTheDescriptionsOfTheProcedures() {
        var record = recordOf("id", "p1", "text", "Log in");
        when(repositorySupport.executeSingleReadQuery(
                "MATCH (n:Procedure) WHERE n.description IS NOT NULL RETURN n.${PROP_ID} AS id, n.description AS text"))
                .thenReturn(List.of(record));

        assertThat(repository.findTexts(PROCEDURE)).containsExactly(new NodeText("p1", "Log in"));
    }

    @Test
    void findTexts_shouldReadThePhrasesAndTheElementNames() {
        var phrase = recordOf("id", "ph1", "text", "the user is logged in");
        var element = recordOf("id", "e1", "text", "Login button");
        when(repositorySupport.executeSingleReadQuery(
                "MATCH (n:PhraseEmbedding) WHERE n.phrase IS NOT NULL RETURN n.${PROP_ID} AS id, n.phrase AS text"))
                .thenReturn(List.of(phrase));
        when(repositorySupport.executeSingleReadQuery(
                "MATCH (n:UiElement) WHERE n.name IS NOT NULL RETURN n.${PROP_ID} AS id, n.name AS text"))
                .thenReturn(List.of(element));

        assertThat(repository.findTexts(PHRASE)).containsExactly(new NodeText("ph1", "the user is logged in"));
        assertThat(repository.findTexts(UI_ELEMENT)).containsExactly(new NodeText("e1", "Login button"));
    }

    @Test
    void updateEmbeddings_shouldSetEveryNodesVectorInOneQuery() {
        var first = new float[]{0.1f};
        var second = new float[]{0.2f};

        repository.updateEmbeddings(UI_ELEMENT, List.of(new NodeText("e1", "a"), new NodeText("e2", "b")), List.of(first, second));

        var params = ArgumentCaptor.<Map<String, Object>>captor();
        verify(repositorySupport).executeSingleWriteQuery(
                eq("UNWIND $rows AS row MATCH (n:UiElement {${PROP_ID}: row.id}) SET n.${PROP_EMBEDDING} = row.embedding"),
                params.capture());
        assertThat(params.getValue()).containsOnlyKeys("rows");
        assertThat(params.getValue().get("rows")).isEqualTo(List.of(Map.of("id", "e1", "embedding", first),
                Map.of("id", "e2", "embedding", second)));
    }

    @Test
    void deleteAllSatisfiesEdges_shouldDeleteEverySatisfiesRelationship() {
        repository.deleteAllSatisfiesEdges();

        verify(repositorySupport).executeSingleWriteQuery("MATCH ()-[r:${REL_SATISFIES}]->() DELETE r");
    }

    @Test
    void findProceduresWithEffects_shouldGiveTheIdsOfTheProceduresWithAnEffectPhrase() {
        var id = UUID.randomUUID();
        var record = recordOf("id", id.toString());
        when(repositorySupport.executeSingleReadQuery(
                "MATCH (p:${LABEL_PROCEDURE})-[:${REL_HAS_EFFECT}]->(:${LABEL_PHRASE_EMBEDDING}) RETURN DISTINCT p.${PROP_ID} AS id"))
                .thenReturn(List.of(record));

        assertThat(repository.findProceduresWithEffects()).containsExactly(id);
    }

    private static Record recordOf(String... keysAndValues) {
        var record = mock(Record.class);
        for (int index = 0; index < keysAndValues.length; index += 2) {
            when(record.get(keysAndValues[index])).thenReturn(Values.value(keysAndValues[index + 1]));
        }
        return record;
    }
}
