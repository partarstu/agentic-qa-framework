// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import io.avaje.inject.PostConstruct;
import jakarta.inject.Singleton;
import org.neo4j.driver.Driver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.GraphSchemaGuard;
import org.quaia.knowledge_graph.schema.SchemaMigrationManager;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

@Factory
public class Neo4jFactory implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(Neo4jFactory.class);

    private final String databaseName;
    private final UiTestAgentConfig uiTestAgentConfig;
    private Driver driver;
    private Neo4jMigrationState migrationState;

    public Neo4jFactory(UiTestAgentConfig uiTestAgentConfig) {
        this.uiTestAgentConfig = uiTestAgentConfig;
        this.databaseName = uiTestAgentConfig.getNeo4jDatabase();
    }

    @Bean
    @Singleton
    public Driver driver() {
        this.driver = Neo4jDrivers.create(uiTestAgentConfig);
        return this.driver;
    }

    @Bean
    @Singleton
    public Neo4jMigrationState migrationState(Driver driver) {
        this.migrationState = new Neo4jMigrationState(driver, databaseName);
        return this.migrationState;
    }

    @PostConstruct
    public void initSchema() {
        try {
            SchemaMigrationManager.migrateOnStartup(this.driver, this.databaseName);
            migrationState.markSucceeded();
            LOG.info("Schema migration completed successfully on startup");
        } catch (RuntimeException e) {
            LOG.error("Schema migration failed at startup — will be retried on first DB operation: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        if (this.driver != null) {
            LOG.info("Closing Neo4j driver connection");
            this.driver.close();
        }
    }

    /**
     * Tracks whether the schema migration succeeded and retries it before a query when it failed at startup.
     */
    static class Neo4jMigrationState implements GraphSchemaGuard {
        private final AtomicBoolean succeeded = new AtomicBoolean(false);
        private final ReentrantLock migrationRetryLock = new ReentrantLock();
        private final Driver driver;
        private final String databaseName;

        public Neo4jMigrationState(Driver driver, String databaseName) {
            this.driver = driver;
            this.databaseName = databaseName;
        }

        public boolean isSucceeded() {
            return succeeded.get();
        }

        public void markSucceeded() {
            succeeded.set(true);
        }

        /** Ensures the schema migration has completed, retrying it when it failed at startup; a failure here aborts the current request. */
        @Override
        public void ensureSchemaReady() {
            if (isSucceeded()) {
                return;
            }
            migrationRetryLock.lock();
            try {
                // Double-check after acquiring the lock to avoid duplicate migration attempts
                if (isSucceeded()) {
                    return;
                }
                try {
                    SchemaMigrationManager.migrateOnStartup(driver, databaseName);
                    markSucceeded();
                } catch (Exception e) {
                    throw new DatabaseConnectionException("Schema migration failed during request — cannot proceed without DB", e);
                }
            } finally {
                migrationRetryLock.unlock();
            }
        }
    }
}