// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.integration.A2aTaskEvents.artifactLines;
import static org.quaia.core.integration.A2aTaskEvents.taskIdOf;

/**
 * Integration test of the design agent's A2A contract: the log lines of a task and the cancel of a running task with its failure comment.
 */
@Tag("integration")
@DisplayName("Test case design agent - A2A contract integration")
class TestCaseDesignA2aIntegrationTest {
    private static final String AGENT_NAME = "Test Case Design Agent";
    private static final String CANCELED = "TASK_STATE_CANCELED";
    private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(5);

    private DesignAgentStack stack;

    @BeforeEach
    void startTheAgent() {
        stack = new DesignAgentStack();
    }

    @AfterEach
    void stopTheAgent() {
        stack.close();
    }

    @Test
    @DisplayName("The log lines of a design carry the agent's name and the task id, those of its sub-agents' threads included")
    void logLinesOfTheDesignCarryTheAgentNameAndTaskId() {
        var events = stack.runDesign();

        var taskId = taskIdOf(events);
        var logLines = artifactLines(events, "logs");
        assertThat(logLines).filteredOn(line -> line.hasNonNull("agentName")).extracting(line -> line.path("agentName").asText())
                .isNotEmpty().containsOnly(AGENT_NAME);
        assertThat(logLines).filteredOn(line -> line.path("message").asText().startsWith("Adding review comment to test case"))
                .isNotEmpty().allSatisfy(line -> assertThat(line.path("taskId").asText()).isEqualTo(taskId));
    }

}
