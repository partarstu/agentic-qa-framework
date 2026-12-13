// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

class GenerationAgentsDescriptionTest {

    @Test
    void getAgentTaskDescription_shouldNameWhatEachGenerationAgentDoes() {
        assertThat(mock(AcceptanceCriteriaAgent.class, CALLS_REAL_METHODS).getAgentTaskDescription()).contains("acceptance criteria");
        assertThat(mock(TestStepsAgent.class, CALLS_REAL_METHODS).getAgentTaskDescription()).contains("test steps");
        assertThat(mock(TestCaseCreationAgent.class, CALLS_REAL_METHODS).getAgentTaskDescription()).contains("creating the test cases");
        assertThat(mock(TestCaseFixerAgent.class, CALLS_REAL_METHODS).getAgentTaskDescription()).contains("fixing a test case");
    }
}
