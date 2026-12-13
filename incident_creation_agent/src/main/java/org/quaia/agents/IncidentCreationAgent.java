// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.IncidentCreationResult;

import java.util.List;

/** Reports the failure of a test execution as a Jira bug, unless it duplicates an incident that was already reported. */
public interface IncidentCreationAgent extends GenericAiAgent<IncidentCreationResult> {

    Result<String> createIncident(@UserMessage List<Content> failedExecution);

    @Override
    default String getAgentTaskDescription() {
        return "creating the incident report of a failed test execution";
    }
}
