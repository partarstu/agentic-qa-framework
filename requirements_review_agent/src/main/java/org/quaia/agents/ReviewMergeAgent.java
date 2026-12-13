// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.quaia.agents.FocusedReviewAgent.ReviewFindings;
import org.quaia.core.agents.GenericAiAgent;

import java.util.List;

/** Merges the findings of the focused reviews of one Jira issue into one list of findings. */
public interface ReviewMergeAgent extends GenericAiAgent<ReviewFindings> {

    Result<String> merge(@UserMessage List<Content> focusedReviews);

    @Override
    default String getAgentTaskDescription() {
        return "merging the focused reviews of a Jira issue";
    }
}
