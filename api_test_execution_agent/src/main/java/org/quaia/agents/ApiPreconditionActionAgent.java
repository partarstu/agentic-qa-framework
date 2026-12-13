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
 * Agent responsible for executing and verifying API test case preconditions.
 * <p>
 * This agent handles setup operations such as:
 * <ul>
 * <li>Creating test data via API calls</li>
 * <li>Setting up authentication tokens</li>
 * <li>Initializing session state</li>
 * <li>Creating required resources before test execution</li>
 * </ul>
 * <p>
 * After execution, it also verifies that the precondition was successfully met by:
 * <ul>
 * <li>Checking API response status codes and bodies</li>
 * <li>Validating that expected resources were created</li>
 * <li>Confirming authentication tokens are valid</li>
 * <li>Verifying data state matches expectations</li>
 * </ul>
 */
public interface ApiPreconditionActionAgent extends GenericAiAgent<VerificationExecutionResult> {
    Result<String> execute(@UserMessage List<Content> userMessage);

    @Override
    default String getAgentTaskDescription() {
        return "Executing and verifying API test preconditions";
    }
}
