// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig.AgentVariables;
import org.quaia.core.AgentConfig;

@Singleton
public class RequirementsReviewAgentConfig extends AgentConfig {
    private static final String FOCUS_AREA_COUNT_VARIABLE = "REQUIREMENTS_REVIEW_FOCUS_AREA_COUNT";
    private static final String MISSING_EMBEDDING_SERVICE_MESSAGE =
            "%s retrieval is enabled but EMBEDDING_SERVICE_URL is not configured. Disable %s or configure the embedding service.";

    private final ConfigProperty<Integer> focusAreaCount;
    private final ConfigProperty<String> focusedReviewPromptVersion;
    private final ConfigProperty<String> mergePromptVersion;

    @Inject
    public RequirementsReviewAgentConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public RequirementsReviewAgentConfig(@NotNull Function<String, String> environment) {
        super(environment, AgentVariables.of("REQUIREMENTS_REVIEW"));
        this.focusAreaCount = loadPropertyAsInteger("requirements.review.focus.area.count", FOCUS_AREA_COUNT_VARIABLE, false);
        this.focusedReviewPromptVersion = loadPropertyAsString("requirements.review.focus.agent.prompt.version",
                "REQUIREMENTS_REVIEW_FOCUS_AGENT_PROMPT_VERSION", false);
        this.mergePromptVersion = loadPropertyAsString("requirements.review.merge.agent.prompt.version",
                "REQUIREMENTS_REVIEW_MERGE_AGENT_PROMPT_VERSION", false);
        requirePositive(FOCUS_AREA_COUNT_VARIABLE, focusAreaCount.value());
        requireEmbeddingServiceFor("Confluence", "CONFLUENCE_RETRIEVAL_ENABLED", documentRetrieval().confluenceEnabled());
        requireEmbeddingServiceFor("SharePoint", "SHAREPOINT_RETRIEVAL_ENABLED", documentRetrieval().sharepointEnabled());
    }

    /** The highest number of focus areas the requirements of one task are reviewed for. */
    public int getFocusAreaCount() {
        return focusAreaCount.value();
    }

    /** Whether any document source is enabled, so that the review takes the reference documentation into account. */
    public boolean isDocumentRetrievalEnabled() {
        return documentRetrieval().confluenceEnabled() || documentRetrieval().sharepointEnabled();
    }

    public @NotNull String getFocusedReviewPromptVersion() {
        return focusedReviewPromptVersion.value();
    }

    public @NotNull String getMergePromptVersion() {
        return mergePromptVersion.value();
    }

    private void requireEmbeddingServiceFor(String source, String switchVariable, boolean retrievalEnabled) {
        if (retrievalEnabled && embeddingService().url().isEmpty()) {
            throw new IllegalArgumentException(MISSING_EMBEDDING_SERVICE_MESSAGE.formatted(source, switchVariable));
        }
    }
}
