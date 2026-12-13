// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.BeanScope;
import io.avaje.inject.BeanScopeBuilder;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.quaia.core.AbstractServer;
import org.quaia.core.telemetry.GenAiMetrics;

import java.lang.reflect.Modifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServerTest {

    @Test
    void main_shouldExistAsStaticBootstrapEntryPoint() throws NoSuchMethodException {
        var mainMethod = Server.class.getDeclaredMethod("main");

        assertThat(Modifier.isStatic(mainMethod.getModifiers())).isTrue();
        assertThat(mainMethod.getReturnType()).isEqualTo(void.class);
    }

    @Test
    void main_shouldKeepTheBeanScopeOpen_whenTheServerHasStarted() {
        var builder = mock(BeanScopeBuilder.class, RETURNS_SELF);
        var scope = mock(BeanScope.class);
        var server = mock(AbstractServer.class);
        when(builder.build()).thenReturn(scope);
        when(scope.get(AbstractServer.class)).thenReturn(server);

        try (MockedStatic<BeanScope> beanScope = mockStatic(BeanScope.class)) {
            beanScope.when(BeanScope::builder).thenReturn(builder);

            Server.main();
        }

        verify(builder).shutdownHook(true);
        verify(server).start();
        verify(scope, never()).close();
    }

    @Test
    void beanScope_shouldWireTheAgentBeansUnambiguously() {
        try (var scope = BeanScope.builder().build()) {
            assertThat(scope.get(AbstractServer.class)).isNotNull();
            assertThat(scope.get(GenAiMetrics.class)).isNotNull();
            var card = scope.get(AgentCard.class);
            assertThat(card.name()).isEqualTo("API Test Execution Agent");
            assertThat(card.supportedInterfaces().getFirst().url()).isEqualTo(scope.get(ApiTestAgentConfig.class).getExternalUrl());
        }
    }
}
