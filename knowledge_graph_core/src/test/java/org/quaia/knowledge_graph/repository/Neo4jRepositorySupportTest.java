// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.neo4j.driver.Driver;
import org.neo4j.driver.EagerResult;
import org.neo4j.driver.ExecutableQuery;
import org.neo4j.driver.QueryConfig;
import org.neo4j.driver.Record;
import org.neo4j.driver.RoutingControl;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionCallback;
import org.neo4j.driver.TransactionContext;
import org.neo4j.driver.Values;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.quaia.knowledge_graph.KnowledgeGraphConfig;
import org.quaia.knowledge_graph.model.node.PhraseEmbedding;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.GraphSchemaGuard;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.SchemaVersion;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Neo4jRepositorySupportTest {
    private Neo4jRepositorySupport repositorySupport;

    private Driver driver;
    private GraphSchemaGuard schemaGuard;

    @BeforeEach
    void setUp() {
        driver = mock(Driver.class);
        schemaGuard = mock(GraphSchemaGuard.class);
        var config = mock(KnowledgeGraphConfig.class);
        when(config.getNeo4jDatabase()).thenReturn("neo4j");
        repositorySupport = new Neo4jRepositorySupport(driver, config, schemaGuard);
    }

    @Test
    @DisplayName("single queries run after the schema check and return the records")
    void executeSingleQueries_shouldReturnTheRecords_whenTheSchemaIsReady() {
        var record = mock(Record.class);
        var query = mock(ExecutableQuery.class, RETURNS_SELF);
        var result = mock(EagerResult.class);
        when(driver.executableQuery(anyString())).thenReturn(query);
        when(query.execute()).thenReturn(result);
        when(result.records()).thenReturn(List.of(record));

        assertThat(repositorySupport.executeSingleReadQuery("RETURN 1")).containsExactly(record);
        assertThat(repositorySupport.executeSingleWriteQuery("CREATE (n)")).containsExactly(record);
        verify(schemaGuard, times(2)).ensureSchemaReady();
    }

    @Test
    @DisplayName("an unavailable database is reported as a connection failure for single and complex queries")
    void executeQueries_shouldReportAConnectionFailure_whenTheDatabaseIsUnavailable() {
        var query = mock(ExecutableQuery.class, RETURNS_SELF);
        when(driver.executableQuery(anyString())).thenReturn(query);
        when(query.execute()).thenThrow(new ServiceUnavailableException("down"));
        when(driver.session(any(SessionConfig.class))).thenThrow(new ServiceUnavailableException("down"));
        TransactionCallback<String> readCallback = _ -> "value";
        Consumer<TransactionContext> writeAction = _ -> {
        };

        assertThatThrownBy(() -> repositorySupport.executeSingleReadQuery("RETURN 1")).isInstanceOf(DatabaseConnectionException.class);
        assertThatThrownBy(() -> repositorySupport.executeSingleWriteQuery("CREATE (n)")).isInstanceOf(DatabaseConnectionException.class);
        assertThatThrownBy(() -> repositorySupport.executeComplexReadQuery(readCallback)).isInstanceOf(DatabaseConnectionException.class);
        assertThatThrownBy(() -> repositorySupport.executeComplexWriteQuery(writeAction)).isInstanceOf(DatabaseConnectionException.class);
        assertThatThrownBy(() -> repositorySupport.executeComplexWriteQuery(readCallback)).isInstanceOf(DatabaseConnectionException.class);
    }

    @Test
    @DisplayName("complex queries run in a managed transaction of a session")
    void executeComplexQueries_shouldRunInAManagedTransaction() {
        var session = mock(Session.class);
        when(driver.session(any(SessionConfig.class))).thenReturn(session);
        TransactionCallback<String> callback = _ -> "value";
        Consumer<TransactionContext> writeAction = _ -> {
        };
        when(session.executeRead(callback)).thenReturn("read");
        when(session.executeWrite(callback)).thenReturn("written");

        assertThat(repositorySupport.executeComplexReadQuery(callback)).isEqualTo("read");
        assertThat(repositorySupport.executeComplexWriteQuery(callback)).isEqualTo("written");
        repositorySupport.executeComplexWriteQuery(writeAction);

        verify(session).executeWriteWithoutResult(writeAction);
        verify(session, times(3)).close();
    }

    @Test
    @DisplayName("a query does not reach the database when the schema guard reports the schema is not ready")
    void executeSingleReadQuery_shouldNotQuery_whenSchemaIsNotReady() {
        doThrow(new DatabaseConnectionException("not ready", new IllegalStateException())).when(schemaGuard).ensureSchemaReady();

        assertThatThrownBy(() -> repositorySupport.executeSingleReadQuery("RETURN 1"))
                .isInstanceOf(DatabaseConnectionException.class);
        verifyNoInteractions(driver);
    }

    @Test
    @DisplayName("cypher selects Cypher 25 for every query, independent of the database default language")
    void cypher_shouldPrefixTheQueryWithCypher25() {
        assertThat(repositorySupport.cypher("MATCH (n:${LABEL_PROCEDURE}) RETURN n"))
                .isEqualTo("CYPHER 25 MATCH (n:Procedure) RETURN n");
    }

    @Test
    @DisplayName("cypher resolves the vector index tokens to the index names the schema migrations create")
    void cypher_shouldResolveVectorIndexTokens() {
        assertThat(repositorySupport.cypher("${INDEX_PHRASE_EMBEDDING} ${INDEX_PROCEDURE_EMBEDDING} ${INDEX_UI_ELEMENT_EMBEDDING}"))
                .isEqualTo("CYPHER 25 phrase_embedding_vector_index procedure_embedding_index ui_element_embedding_index")
                .contains(PhraseEmbedding.VECTOR_INDEX, Procedure.VECTOR_INDEX, UiElement.VECTOR_INDEX);
    }

    @Nested
    class SchemaVersionTests {
        private final ExecutableQuery query = mock(ExecutableQuery.class, RETURNS_SELF);
        private final EagerResult result = mock(EagerResult.class);

        @BeforeEach
        void setUp() {
            when(driver.executableQuery(anyString())).thenReturn(query);
            when(query.execute()).thenReturn(result);
        }

        @Test
        void read_shouldReturnTheStoredVersion_readOnTheReadRouteOfTheDatabase() {
            var versionRecord = mock(Record.class);
            when(versionRecord.get(SchemaVersion.PROP_VERSION)).thenReturn(Values.value(7));
            when(result.records()).thenReturn(List.of(versionRecord));

            assertThat(SchemaVersion.read(driver, "graph")).isEqualTo(7);

            verify(driver).executableQuery("CYPHER 25 MATCH (sv:SchemaVersion) RETURN sv.version AS version");
            var configCaptor = ArgumentCaptor.forClass(QueryConfig.class);
            verify(query).withConfig(configCaptor.capture());
            assertThat(configCaptor.getValue().database()).contains("graph");
            assertThat(configCaptor.getValue().routing()).isEqualTo(RoutingControl.READ);
        }

        @Test
        void read_shouldReturnZero_whenTheGraphHasNoSchemaVersion() {
            when(result.records()).thenReturn(List.of());

            assertThat(SchemaVersion.read(driver, "graph")).isZero();
        }
    }
}
