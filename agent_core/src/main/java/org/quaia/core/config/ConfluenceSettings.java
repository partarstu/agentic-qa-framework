// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.Optional;

/**
 * @param listPageSize the page size of the Confluence listing calls
 * @param maxRetries   how often a Confluence call that failed with a retryable status is repeated
 */
public record ConfluenceSettings(@NotNull Optional<String> url, @NotNull Optional<String> username, @NotNull Optional<String> apiToken,
                                 int listPageSize, int maxRetries, @NotNull Duration timeout) {

    @Override
    public @NotNull String toString() {
        return "ConfluenceSettings[url=%s, username=%s]".formatted(url, username);
    }

    public static @NotNull ConfluenceSettings load(@NotNull ConfigSource source) {
        return new ConfluenceSettings(
                ConfigSource.nonBlank(source.loadPropertyAsString("confluence.url", "CONFLUENCE_URL", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("confluence.username", "CONFLUENCE_USERNAME", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("confluence.api.token", "CONFLUENCE_API_TOKEN", true)),
                source.loadPropertyAsInteger("rag.confluence.list.page.size", "RAG_CONFLUENCE_LIST_PAGE_SIZE", false).value(),
                source.loadPropertyAsInteger("rag.confluence.max.retries", "RAG_CONFLUENCE_MAX_RETRIES", false).value(),
                ConfigSource.secondsToDuration(source.loadPropertyAsDouble(
                        "rag.confluence.timeout.seconds", "RAG_CONFLUENCE_TIMEOUT_SECONDS", false).value()));
    }
}
