// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.time.Duration;

/** The address of the Atlassian MCP server, the timeout of one call and the longest an MCP session may stay open. */
public record AtlassianMcpSettings(@NotNull String serverUrl, @NotNull Duration serverTimeout, @NotNull Duration sessionLifecycleTimeout) {

    public static @NotNull AtlassianMcpSettings load(@NotNull ConfigSource source) {
        return new AtlassianMcpSettings(
                source.loadPropertyAsString("atlassian.mcp.server.url", "ATLASSIAN_MCP_SERVER_URL", false).value(),
                Duration.ofSeconds(source.loadPropertyAsInteger("mcp.server.timeout.seconds", "MCP_SERVER_TIMEOUT_SECONDS", false).value()),
                Duration.ofSeconds(source.loadPropertyAsInteger(
                        "mcp.session.lifecycle.timeout.seconds", "MCP_SESSION_LIFECYCLE_TIMEOUT_SECONDS", false).value()));
    }
}
