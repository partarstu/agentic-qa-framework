// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class TestManagementClientTest {
    public static final StoredTestCase LOGIN = new StoredTestCase("PROJ-T1", List.of("ui"), "Login", "Log in with valid credentials",
            "generated", "A registered user", List.of(new TestStep("Submit the form", List.of("user: a"), "The dashboard opens")),
            "PROJ-1", List.of());

    @Nested
    class StoredTestCaseTests {
        @Test
        void plainText_shouldSeparateNameObjectivePreconditionsAndStepsByABlankLine() {
            assertThat(Arrays.asList(LOGIN.plainText().split("\n\n"))).containsExactly(
                    "Name: Login",
                    "Objective: Log in with valid credentials",
                    "Preconditions: A registered user",
                    "- Action: Submit the form; Data: user: a; Expected: The dashboard opens");
        }

        @Test
        void plainText_shouldHoldNoKeyLabelOrComment() {
            assertThat(LOGIN.plainText()).doesNotContain("PROJ-T1").doesNotContain("ui").doesNotContain("generated");
        }

        @Test
        void plainText_shouldWriteOneLinePerStepWithItsDataJoined_andEmptyPreconditions() {
            var steps = List.of(new TestStep("Open", List.of("a", "b"), "Opened"), new TestStep("Close", null, "Closed"),
                    new TestStep("Wait", List.of("a", ""), "Done"));
            var testCase = new StoredTestCase(null, List.of(), "N", "O", "", null, steps, null, List.of());

            assertThat(testCase.plainText()).isEqualTo("""
                    Name: N

                    Objective: O

                    Preconditions:\s

                    - Action: Open; Data: a, b; Expected: Opened
                    - Action: Close; Data: ; Expected: Closed
                    - Action: Wait; Data: a, ; Expected: Done""");
        }

        @Test
        void plainText_shouldLeaveOutTheStepsPart_whenTheTestCaseHasNoSteps() {
            var testCase = new StoredTestCase(null, List.of(), "N", "O", "", "P", List.of(), null, List.of());

            assertThat(testCase.plainText()).isEqualTo("Name: N\n\nObjective: O\n\nPreconditions: P");
        }

        @Test
        void constructor_shouldKeepItsOwnCopiesOfTheLists_andTakeMissingListsAsEmpty() {
            var labels = new ArrayList<>(List.of("ui"));
            var testCase = new StoredTestCase("K", labels, "N", "O", "", null, null, null, List.of());
            labels.add("api");

            assertThat(testCase.labels()).containsExactly("ui");
            assertThat(testCase.steps()).isEmpty();
            assertThat(new StoredTestCase("K", null, "N", "O", "", null, List.of(), null, List.of()).labels()).isEmpty();
        }

        @Test
        void json_shouldBeTheExchangedTestCaseObject_withEachStepsActionExpectedResultsAndTestData() throws Exception {
            var json = new ObjectMapper();

            assertThat(json.readTree(json.writeValueAsString(LOGIN))).isEqualTo(json.readTree("""
                    {"key": "PROJ-T1", "labels": ["ui"], "name": "Login", "summary": "Log in with valid credentials",
                     "comment": "generated",
                     "preconditions": "A registered user",
                     "steps": [{"action": "Submit the form", "expectedResults": "The dashboard opens", "testData": ["user: a"]}],
                     "parentIssueKey": "PROJ-1"}"""));
        }
    }
}
