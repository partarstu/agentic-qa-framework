// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import io.avaje.inject.Lazy;
import org.quaia.core.AgentConfig;

import static io.avaje.inject.Lazy.Kind.PROVIDER;

/** Provides the client of the configured test management system to the agents that inject it through a {@code Provider}. */
@Factory
public class TestManagementFactory {

    // Lazy, so that an agent which never uses the test management system does not need its settings.
    @Bean
    @Lazy(PROVIDER)
    TestManagementClient testManagementClient(AgentConfig config) {
        return switch (config.testManagement().system()) {
            case ZEPHYR -> new ZephyrClient(config.testManagement());
            case XRAY -> new XrayClient(config);
        };
    }
}
