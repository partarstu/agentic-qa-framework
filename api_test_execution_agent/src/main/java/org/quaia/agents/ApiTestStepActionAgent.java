// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.dto.VerificationExecutionResult;

import java.util.List;

/**
 * Agent responsible for executing and verifying API test step actions.
 * <p>
 * This agent handles the execution of individual API test steps including:
 * <ul>
 * <li>Sending HTTP requests with various methods and authentication</li>
 * <li>Processing request/response data</li>
 * <li>Storing extracted values in context for later use</li>
 * <li>Handling data-driven test scenarios</li>
 * </ul>
 * <p>
 * After execution, it also verifies test step expected results by:
 * <ul>
 * <li>Validating API response status codes match expectations</li>
 * <li>Checking response body content against expected values</li>
 * <li>Verifying JSON path values and structure</li>
 * <li>Validating response schema compliance</li>
 * </ul>
 */
public interface ApiTestStepActionAgent extends GenericAiAgent<VerificationExecutionResult> {

    Result<String> execute(@UserMessage List<Content> userMessage);


    @Override
    default String getAgentTaskDescription() {
        return "Executing and verifying API test step actions";
    }
}
