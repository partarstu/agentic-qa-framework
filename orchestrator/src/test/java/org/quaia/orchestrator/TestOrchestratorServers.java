// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.dashboard.DashboardAuth;
import org.quaia.orchestrator.dashboard.DashboardStateMaintenance;
import org.quaia.orchestrator.dashboard.StreamingHub;

import java.util.List;

import static org.mockito.Mockito.mock;

/** Orchestrator servers that serve only the given route groups, for the tests of a subsystem's routes over HTTP. */
public final class TestOrchestratorServers {
    private TestOrchestratorServers() {
    }

    public static OrchestratorServer serving(OrchestratorConfig config, DashboardAuth auth, RouteGroup... routeGroups) {
        return new OrchestratorServer(config, auth, List.of(routeGroups), mock(DashboardStateMaintenance.class), mock(StreamingHub.class),
                List.of());
    }
}
