// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import org.jetbrains.annotations.NotNull;

import java.util.Map;
import java.util.function.Function;

/** Real agent configurations whose environment variables a test sets. */
public final class TestAgentConfigs {
    private TestAgentConfigs() {
    }

    /** The real environment with these variables set on top of it, as a configuration's constructor takes it. */
    public static @NotNull Function<String, String> environment(@NotNull Map<String, String> variables) {
        return name -> variables.containsKey(name) ? variables.get(name) : System.getenv(name);
    }

    /** The configuration of the module under test with these variables set on top of the real environment. */
    public static @NotNull AgentConfig withEnvironment(@NotNull Map<String, String> variables) {
        return new AgentConfig(environment(variables));
    }
}
