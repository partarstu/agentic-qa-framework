// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.TestCaseDesignResult;

import java.util.List;

/** Drives the design of a story's test cases through its steps, from fetching the story to publishing the test cases. */
public interface TestCaseDesignAgent extends GenericAiAgent<TestCaseDesignResult> {

    Result<String> design(@UserMessage List<Content> designRequest);

    @Override
    default String getAgentTaskDescription() {
        return "designing the test cases of a Jira user story";
    }
}
