// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.dto.DesignedTestCase;

import java.util.List;

/** Fixes one test case of a design according to the review findings it has to resolve. */
public interface TestCaseFixerAgent extends GenericAiAgent<DesignedTestCase> {

    Result<String> fix(@UserMessage List<Content> storyContextAndFixRequest);

    @Override
    default String getAgentTaskDescription() {
        return "fixing a test case according to its review findings";
    }
}
