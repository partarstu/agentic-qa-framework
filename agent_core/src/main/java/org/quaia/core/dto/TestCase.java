// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import dev.langchain4j.model.output.structured.Description;

import static java.util.Objects.requireNonNullElse;

import java.util.List;

@Description("A test case to execute.")
public record TestCase(
        @Description("The name of the test case, summarizing its purpose.") String name,
        @Description("All preconditions which need to be fulfilled before the test execution can be started.")
        List<Precondition> preconditions,
        @Description({"The test case data table, as key/value entries taken verbatim from the test case. It is available to every ",
                "precondition and test step. Allowed to be empty."})
        List<DataEntry> testData,
        @Description("A list of test steps that make up the test case.") List<TestStep> testSteps) {

    public TestCase {
        preconditions = List.copyOf(requireNonNullElse(preconditions, List.of()));
        testData = List.copyOf(requireNonNullElse(testData, List.of()));
    }

    /**
     * A single precondition of a test case, together with the data the test case supplies for it.
     */
    @Description("A single precondition which needs to be fulfilled before the test execution can be started.")
    public record Precondition(
            @Description("A natural language description of the state the application must be in.") String description,
            @Description("The data this precondition needs, taken verbatim from the test case. Allowed to be empty.")
            List<String> relevantData) {

        public Precondition {
            relevantData = List.copyOf(requireNonNullElse(relevantData, List.of()));
        }
    }

    /**
     * One entry of the test case's data table: the name under which the value is addressed in the test steps and the value itself.
     */
    @Description("A single key/value entry of the test case data table.")
    public record DataEntry(
            @Description("The name of the data entry, exactly as it appears in the test case.") String key,
            @Description("The value of the data entry, taken verbatim from the test case.") String value) {
    }

    @Description("A single test step in a test case")
    public record TestStep (
            @Description("A natural language description of the action to perform in this step.")
            String stepDescription,
            @Description("A test data to be used as input for the step. Allowed to be empty.")
            List<String> testData,
            @Description({"The expected outcome or state of the application after the step is executed. This is used for verification. " +
                    "Allowed to be empty"})
            String expectedResults) {
    }
}