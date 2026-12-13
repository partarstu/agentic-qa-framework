// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.junit.jupiter.api.Test;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.UiStateCheckAgent;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CommonToolsTest {

    @Test
    void removePanelSecrets_shouldDropThePanelPasswordAndTlsPair_andKeepTheRestOfTheEnvironment() {
        var environment = new HashMap<>(Map.of("PANEL_PASSWORD", "secret-password", "PANEL_TLS_CERT", "cert", "PANEL_TLS_KEY", "key",
                "DISPLAY", ":1", "PANEL_PORT", "8443"));

        CommonTools.removePanelSecrets(environment);

        assertThat(environment).containsOnly(Map.entry("DISPLAY", ":1"), Map.entry("PANEL_PORT", "8443"));
    }

    @Test
    void buildBrowserStartupCommand_shouldStartTheConfiguredBrowserWithTheUrl() {
        var config = mock(UiTestAgentConfig.class);
        when(config.getBrowserCommand()).thenReturn("google-chrome");
        var tools = new CommonTools(mock(UiStateCheckAgent.class), config);

        var command = tools.buildBrowserStartupCommand("http://example.test");

        assertThat(command).startsWith("google-chrome").endsWith("http://example.test");
    }

    @Test
    void buildBrowserStartupCommand_shouldHideTheRestorePagesBubbleOfAnUncleanShutdown() {
        var config = mock(UiTestAgentConfig.class);
        when(config.getBrowserCommand()).thenReturn("google-chrome");
        var tools = new CommonTools(mock(UiStateCheckAgent.class), config);

        var command = tools.buildBrowserStartupCommand("http://example.test");

        assertThat(command).contains("--hide-crash-restore-bubble");
    }

    @Test
    void buildBrowserStartupCommand_shouldKeepThePinnedBrowserFromAskingForAnUpdate() {
        var config = mock(UiTestAgentConfig.class);
        when(config.getBrowserCommand()).thenReturn("google-chrome");
        var tools = new CommonTools(mock(UiStateCheckAgent.class), config);

        var command = tools.buildBrowserStartupCommand("http://example.test");

        assertThat(command).contains("--simulate-outdated-no-au=Tue, 31 Dec 2099 23:59:59 GMT");
    }
}
