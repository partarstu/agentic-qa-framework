// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.BeanScope;
import org.quaia.core.AbstractServer;
import org.quaia.panel.PanelServer;
import org.quaia.utils.UiCommonUtils;

public class Server {

    public static void main(String[] args) {
        start(AbstractServer.launch());
    }

    // The panel starts first, so a refused panel configuration ends the process before the A2A port is open
    static void start(BeanScope scope) {
        UiCommonUtils.setHdrCorrectionEnabled(scope.get(UiTestAgentConfig.class).isHdrCorrectionEnabled());
        scope.get(PanelServer.class).start();
        scope.get(AbstractServer.class).start();
    }
}