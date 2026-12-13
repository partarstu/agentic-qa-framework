// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.Driver;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.Neo4jFactory.Neo4jMigrationState;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;
import org.quaia.knowledge_graph.schema.SchemaMigrationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

class Neo4jFactoryTest {
    @Test
    void initSchema_shouldMigrateOnTheCallingThreadAndMarkTheMigrationSucceeded() {
        var factory = factoryForDatabase("graph");
        var driver = mock(Driver.class);
        var migrationState = factory.migrationState(driver);
        var callingThread = Thread.currentThread();
        try (var migrations = mockStatic(SchemaMigrationManager.class)) {
            migrations.when(() -> SchemaMigrationManager.migrateOnStartup(any(), eq("graph")))
                    .thenAnswer(_ -> {
                        assertThat(Thread.currentThread()).isSameAs(callingThread);
                        return null;
                    });

            factory.initSchema();

            migrations.verify(() -> SchemaMigrationManager.migrateOnStartup(any(), eq("graph")));
        }
        assertThat(migrationState.isSucceeded()).isTrue();
    }

    @Test
    void initSchema_shouldLeaveTheMigrationForTheFirstQuery_whenItFailsAtStartup() {
        var factory = factoryForDatabase("graph");
        var migrationState = factory.migrationState(mock(Driver.class));
        try (var migrations = mockStatic(SchemaMigrationManager.class)) {
            migrations.when(() -> SchemaMigrationManager.migrateOnStartup(any(), anyString())).thenThrow(new IllegalStateException("down"));

            factory.initSchema();
        }
        assertThat(migrationState.isSucceeded()).isFalse();
    }

    private static Neo4jFactory factoryForDatabase(String database) {
        var config = mock(UiTestAgentConfig.class);
        when(config.getNeo4jDatabase()).thenReturn(database);
        return new Neo4jFactory(config);
    }

    @Nested
    class Neo4jMigrationStateTests {
        private static final String DATABASE = "neo4j";

        private final Driver driver = mock(Driver.class);
        private final Neo4jMigrationState migrationState = new Neo4jMigrationState(driver, DATABASE);

        @Test
        void ensureSchemaReady_shouldNotMigrate_whenStartupMigrationSucceeded() {
            migrationState.markSucceeded();

            try (var migrations = mockStatic(SchemaMigrationManager.class)) {
                migrationState.ensureSchemaReady();

                migrations.verify(() -> SchemaMigrationManager.migrateOnStartup(any(), anyString()), never());
            }
        }

        @Test
        void ensureSchemaReady_shouldMigrateOnceAndMarkSucceeded_whenStartupMigrationFailed() {
            try (var migrations = mockStatic(SchemaMigrationManager.class)) {
                migrationState.ensureSchemaReady();
                migrationState.ensureSchemaReady();

                migrations.verify(() -> SchemaMigrationManager.migrateOnStartup(driver, DATABASE));
                assertThat(migrationState.isSucceeded()).isTrue();
            }
        }

        @Test
        void ensureSchemaReady_shouldThrowDatabaseConnectionException_whenMigrationFails() {
            try (var migrations = mockStatic(SchemaMigrationManager.class)) {
                migrations.when(() -> SchemaMigrationManager.migrateOnStartup(driver, DATABASE)).thenThrow(new IllegalStateException("down"));

                assertThatThrownBy(migrationState::ensureSchemaReady)
                        .isInstanceOf(DatabaseConnectionException.class)
                        .hasCauseInstanceOf(IllegalStateException.class);
                assertThat(migrationState.isSucceeded()).isFalse();
            }
        }
    }
}
