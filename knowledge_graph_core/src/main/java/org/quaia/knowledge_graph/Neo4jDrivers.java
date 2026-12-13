// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.jetbrains.annotations.NotNull;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.exceptions.AuthenticationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;

/**
 * Creates the Neo4j driver of the knowledge graph from its configuration.
 */
public final class Neo4jDrivers {
    private static final Logger LOG = LoggerFactory.getLogger(Neo4jDrivers.class);

    private Neo4jDrivers() {
    }

    public static @NotNull Driver create(@NotNull KnowledgeGraphConfig config) {
        var uri = config.getVectorDbUrl();
        var username = config.getNeo4jUsername();
        var password = config.getVectorDbToken();
        LOG.info("Initializing Neo4j driver connection to '{}' as user '{}'", uri, username);

        if (password == null || password.isBlank()) {
            throw new IllegalStateException(
                    "Neo4j password is not configured. Set VECTOR_DB_KEY environment variable or vector.db.key in config.properties");
        }

        Config driverConfig = Config.builder()
                .withMaxConnectionPoolSize(config.getNeo4jMaxConnectionPoolSize())
                .withConnectionAcquisitionTimeout(config.getNeo4jConnectionAcquisitionTimeoutSeconds(), TimeUnit.SECONDS)
                .withConnectionTimeout(config.getNeo4jConnectionTimeoutSeconds(), TimeUnit.SECONDS)
                // Allow the driver to retry failed managed transactions (~10 connection-timeout cycles by default)
                .withMaxTransactionRetryTime(config.getNeo4jMaxTransactionRetryTimeSeconds(), TimeUnit.SECONDS)
                .build();

        try {
            var driver = GraphDatabase.driver(uri, AuthTokens.basic(username, password), driverConfig);
            LOG.info("Neo4j driver created for '{}' as user '{}'", uri, username);
            return driver;
        } catch (AuthenticationException e) {
            throw new IllegalStateException(
                    "Neo4j authentication failed for user '%s' at '%s'. Verify VECTOR_DB_KEY matches the server's configured password"
                            .formatted(username, uri), e);
        }
    }
}
