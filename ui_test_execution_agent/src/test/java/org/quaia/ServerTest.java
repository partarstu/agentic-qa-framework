// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.BeanScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AbstractServer;
import org.quaia.panel.PanelServer;
import org.quaia.utils.UiCommonUtils;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServerTest {
    private final BeanScope scope = mock(BeanScope.class);
    private final PanelServer panelServer = mock(PanelServer.class);
    private final AbstractServer agentServer = mock(AbstractServer.class);
    private final UiTestAgentConfig config = mock(UiTestAgentConfig.class);

    @BeforeEach
    void setUp() {
        when(scope.get(PanelServer.class)).thenReturn(panelServer);
        when(scope.get(UiTestAgentConfig.class)).thenReturn(config);
    }

    @Test
    void start_shouldStartThePanelServerAndThenTheAgentServer() {
        when(scope.get(AbstractServer.class)).thenReturn(agentServer);

        Server.start(scope);

        var inOrder = inOrder(panelServer, agentServer);
        inOrder.verify(panelServer).start();
        inOrder.verify(agentServer).start();
    }

    @Test
    void start_shouldSetTheHdrCorrectionFromTheConfig_beforeAnyServerStarts() {
        when(scope.get(AbstractServer.class)).thenReturn(agentServer);
        when(config.isHdrCorrectionEnabled()).thenReturn(true);

        try (var uiCommonUtils = mockStatic(UiCommonUtils.class)) {
            doAnswer(_ -> {
                uiCommonUtils.verify(() -> UiCommonUtils.setHdrCorrectionEnabled(true));
                return null;
            }).when(panelServer).start();

            Server.start(scope);
        }

        verify(panelServer).start();
    }

    @Test
    void start_shouldNotOpenTheAgentPort_whenThePanelConfigurationIsRefused() {
        doThrow(new IllegalStateException("panel.password must be set")).when(panelServer).start();

        assertThatThrownBy(() -> Server.start(scope)).isInstanceOf(IllegalStateException.class);

        verify(agentServer, never()).start();
    }
}
