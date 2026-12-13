// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;

public class ResetHintsAndHistoryTest {

    @Test
    @Disabled("Integration test for resetting hints and history in remote Neo4j DB, requires manual trigger")
    public void testReset() {
        var config = new UiTestAgentConfig();
        String uri = config.getVectorDbUrl();
        String user = config.getNeo4jUsername();
        String pass = config.getVectorDbToken();

        try (Driver driver = GraphDatabase.driver(uri, AuthTokens.basic(user, pass))) {
            System.out.println("Executing reset...");

            System.out.println("Deleting failure hints...");
            driver.executableQuery("MATCH (fc:FailureContext) DETACH DELETE fc").execute();

            System.out.println("Clearing UI element location history...");
            driver.executableQuery("""
                    MATCH (el:UiElement)
                    REMOVE el.stabilityScore,
                           el.avgLocationTimeMs,
                           el.locationRetriesCount,
                           el.lastLocatedAt
                    """).execute();

            System.out.println("Reset successfully.");
        }
    }
}
