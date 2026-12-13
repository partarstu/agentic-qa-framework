// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.DocumentConversionSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.config.TestManagementSettings;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.config.TestManagementSettings.TestManagementSystem.XRAY;
import static org.quaia.core.config.TestManagementSettings.TestManagementSystem.ZEPHYR;

class TestManagementFactoryTest {
    private final AgentConfig config = mock(AgentConfig.class);

    @Test
    void testManagementClient_shouldBeTheZephyrClient_whenZephyrIsConfigured() {
        when(config.testManagement()).thenReturn(new TestManagementSettings(ZEPHYR,
                Optional.of("https://api.zephyrscale.smartbear.com/v2"),
                Optional.of("token"),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                null));

        assertThat(new TestManagementFactory().testManagementClient(config)).isInstanceOf(ZephyrClient.class);
    }

    @Test
    void testManagementClient_shouldBeTheXrayClient_whenXrayIsConfigured() {
        when(config.testManagement()).thenReturn(new TestManagementSettings(XRAY,
                Optional.empty(),
                Optional.empty(),
                Optional.of("https://xray.cloud.getxray.app"),
                Optional.of("id"),
                Optional.of("secret"),
                null));
        when(config.jira()).thenReturn(new JiraSettings(Optional.of("https://example.atlassian.net"),
                Optional.of("qa@example.com"),
                Optional.of("token"),
                null,
                0,
                null,
                List.of()));
        when(config.documentConversion()).thenReturn(new DocumentConversionSettings(Optional.empty(), Duration.ofSeconds(5), 0, 50));

        assertThat(new TestManagementFactory().testManagementClient(config)).isInstanceOf(XrayClient.class);
    }
}
