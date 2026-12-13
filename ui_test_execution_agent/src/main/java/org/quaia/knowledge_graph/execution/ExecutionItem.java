// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.execution;

import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;

import java.util.List;
import java.util.Objects;

/**
 * Sealed interface unifying precondition items and test step items for queue-based execution.
 * Enables exhaustive {@code switch} pattern matching over the two permitted subtypes.
 */
public sealed interface ExecutionItem
        permits ExecutionItem.PreconditionItem, ExecutionItem.TestStepItem {

    String getDescription();

    List<String> getTestData();

    String getExpectedResults();

    /**
     * Represents a test case precondition that must be satisfied before test steps execute.
     */
    record PreconditionItem(Precondition precondition) implements ExecutionItem {
        @Override
        public String getDescription() { return precondition.description(); }

        @Override
        public List<String> getTestData() { return precondition.relevantData(); }

        @Override
        public String getExpectedResults() { return ""; }
    }

    /**
     * Wraps an existing {@link TestStep} for queue-based execution.
     */
    record TestStepItem(TestStep testStep) implements ExecutionItem {
        @Override
        public String getDescription() { return testStep.stepDescription(); }

        @Override
        public List<String> getTestData() { return Objects.requireNonNullElse(testStep.testData(), List.of()); }

        @Override
        public String getExpectedResults() { return Objects.requireNonNullElse(testStep.expectedResults(), ""); }
    }
}
