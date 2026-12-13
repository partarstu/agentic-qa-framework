// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.BeanScope;
import org.junit.jupiter.api.Test;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.TestExecutionContext;

import static org.assertj.core.api.Assertions.assertThat;

class ApiAgentRequestScopeFactoryTest {

    @Test
    void create_shouldWireTheAgentWithTheBeansOfTheAgentsScope_andTheRequestsEmitter() {
        try (var appScope = BeanScope.builder().build();
             var requestScope = appScope.get(ApiAgentRequestScopeFactory.class).create(StreamingEventEmitter.NOOP)) {
            assertThat(requestScope.get(ApiTestAgent.class)).isNotNull();
            assertThat(requestScope.get(ApiTestAgentConfig.class)).isSameAs(appScope.get(ApiTestAgentConfig.class));
            assertThat(requestScope.get(BudgetManager.class)).isSameAs(appScope.get(BudgetManager.class));
            assertThat(requestScope.get(TestExecutionContext.class).getEventEmitter()).isSameAs(StreamingEventEmitter.NOOP);
        }
    }
}
