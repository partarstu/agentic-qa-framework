// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.repository.GraphHealthRepository;

import static org.mockito.Mockito.mock;

/** Builds the real health check over a stubbed repository for tests outside this package, such as the integration tests. */
public final class GraphHealthServices {

    private GraphHealthServices() {
    }

    public static @NotNull GraphHealthService over(@NotNull GraphHealthRepository repository, @NotNull UiTestAgentConfig config) {
        return new GraphHealthService(repository, new GraphHealthHtmlReportGenerator(), config, mock(FailureContextService.class));
    }
}
