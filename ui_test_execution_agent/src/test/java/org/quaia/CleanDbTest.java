// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;

public class CleanDbTest {

    @Test
    @Disabled("Integration test for cleaning remote Neo4j DB, requires manual trigger")
    public void testClean() {
        var config = new UiTestAgentConfig();
        String uri = config.getVectorDbUrl();
        String user = config.getNeo4jUsername();
        String pass = config.getVectorDbToken();

        try (Driver driver = GraphDatabase.driver(uri, AuthTokens.basic(user, pass))) {
            System.out.println("Executing clean...");
            driver.executableQuery("MATCH (n) DETACH DELETE n").execute();
            System.out.println("Executed successfully.");
        }
    }
}