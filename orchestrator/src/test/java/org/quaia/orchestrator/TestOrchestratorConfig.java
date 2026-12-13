// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import java.util.HashMap;
import java.util.Map;

import static org.quaia.core.TestAgentConfigs.environment;

/** An orchestrator configuration that the server starts with, reading the given variables first. */
public final class TestOrchestratorConfig {
    private static final Map<String, String> STARTUP_SECRETS = Map.of("DASHBOARD_USERNAME", "smoke",
            "DASHBOARD_PASSWORD_HASH", "$2b$04$Yh7ZYXdt8u4KdS7sU9TZb.BzmOaBMUJSAC/N8GceHANLZalHnFU8C",
            "DASHBOARD_JWT_SECRET", "jwt-secret", "ANTHROPIC_API_KEY", "test-anthropic-key");

    private TestOrchestratorConfig() {
    }

    /** The given variables with a valid dashboard login and a key of the default model, which the server's start requires. */
    public static OrchestratorConfig startableWith(Map<String, String> environment) {
        var withSecrets = new HashMap<>(STARTUP_SECRETS);
        withSecrets.putAll(environment);
        return new OrchestratorConfig(environment(withSecrets));
    }
}
