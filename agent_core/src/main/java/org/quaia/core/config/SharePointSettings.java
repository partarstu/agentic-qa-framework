// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.util.Optional;

/**
 * @param authorityUrl the authority that issues the app-only Graph tokens; blank when it is configured blank
 * @param graphBaseUrl the base URL of the Microsoft Graph calls; blank when it is configured blank
 */
public record SharePointSettings(@NotNull Optional<String> tenantId, @NotNull Optional<String> clientId,
                                 @NotNull Optional<String> clientSecret, @NotNull String authorityUrl, @NotNull String graphBaseUrl) {

    @Override
    public @NotNull String toString() {
        return "SharePointSettings[tenantId=%s, clientId=%s, authorityUrl=%s, graphBaseUrl=%s]"
                .formatted(tenantId, clientId, authorityUrl, graphBaseUrl);
    }

    public static @NotNull SharePointSettings load(@NotNull ConfigSource source) {
        // A blank URL is kept, so that the first Graph call fails instead of silently reaching the public default.
        return new SharePointSettings(
                ConfigSource.nonBlank(source.loadPropertyAsString("sharepoint.tenant.id", "SHAREPOINT_TENANT_ID", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("sharepoint.client.id", "SHAREPOINT_CLIENT_ID", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("sharepoint.client.secret", "SHAREPOINT_CLIENT_SECRET", true)),
                source.loadPropertyKeepingBlank("sharepoint.authority.url", "SHAREPOINT_AUTHORITY_URL").value(),
                source.loadPropertyKeepingBlank("sharepoint.graph.base.url", "SHAREPOINT_GRAPH_BASE_URL").value());
    }
}
