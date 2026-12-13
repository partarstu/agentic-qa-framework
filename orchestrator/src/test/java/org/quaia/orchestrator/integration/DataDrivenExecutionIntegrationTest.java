// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.integration.XrayDouble;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.integration.OrchestratorStack.Answer;
import org.quaia.orchestrator.integration.OrchestratorStack.TestManagementSystem;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.integration.A2aAgentDouble.completedWith;
import static org.quaia.core.integration.A2aAgentDouble.inTask;
import static org.quaia.core.integration.A2aAgentDouble.textArtifactUpdate;
import static org.quaia.orchestrator.integration.OrchestratorStack.EXECUTABLE_TEST_CASE_TYPE;
import static org.quaia.orchestrator.integration.OrchestratorStack.EXECUTION_AGENT;
import static org.quaia.orchestrator.integration.OrchestratorStack.PROJECT_KEY;
import static org.quaia.orchestrator.integration.OrchestratorStack.jsonOf;
import static org.quaia.orchestrator.integration.OrchestratorStack.readJson;

/** The execution of a data-driven test case read from Xray: one task per row of its dataset, uploaded as the iterations of one test run. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DataDrivenExecutionIntegrationTest {
    private static final String TEST_ISSUE_ID = "10100";
    private static final List<String> ROW_EMAILS = List.of("first@example.com", "second@example.com");

    private OrchestratorStack stack;
    private Answer projectRun;

    @BeforeAll
    void runTheProjectsDataDrivenTestCase() {
        stack = new OrchestratorStack(TestManagementSystem.XRAY);
        stack.xray.answerTests(List.of(dataDrivenTest()));
        // Passed runs raise no incident, so the rows' runs are all that reaches an agent.
        stack.agents.get(EXECUTION_AGENT).answerEachMessage(_ -> inTask(UUID.randomUUID().toString(),
                completedWith(textArtifactUpdate("agentExecutionResult", passedRun()))));
        projectRun = stack.webhook("/execute-tests", Map.of("projectKey", PROJECT_KEY));
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @Test
    void everyRowOfTheDataset_shouldReachTheExecutionAgentAsTheTestDataOfItsOwnTask() {
        var testData = stack.agents.get(EXECUTION_AGENT).sentData().stream()
                .map(data -> data.path("testData").valueStream().map(entry -> "%s=%s".formatted(entry.path("key").asText(),
                        entry.path("value").asText())).toList())
                .toList();

        assertThat(projectRun.status()).as(projectRun.body()).isEqualTo(200);
        assertThat(testData).containsExactly(List.of("email=" + ROW_EMAILS.getFirst()), List.of("email=" + ROW_EMAILS.getLast()));
    }

    @Test
    void theRunsOfTheRows_shouldBeUploadedToXrayAsTheIterationsOfOneTestRunOfThePlan() {
        assertThat(projectRun.json().path("reportingFailures").valueStream().toList()).isEmpty();
        assertThat(stack.xray.executionImports()).singleElement().satisfies(upload -> {
            assertThat(upload.path("info").path("testPlanKey").asText()).isEqualTo(XrayDouble.TEST_PLAN_KEY);
            assertThat(upload.path("tests").valueStream().toList()).singleElement().satisfies(test -> {
                assertThat(test.path("testKey").asText()).isEqualTo(TEST_ISSUE_ID);
                assertThat(test.has("steps")).isFalse();
                var iterations = test.path("iterations").valueStream().toList();
                assertThat(iterations).extracting(iteration -> iteration.path("name").asText())
                        .containsExactly("Iteration 1", "Iteration 2");
                assertThat(iterations).extracting(iteration -> iteration.path("parameters").get(0).path("value").asText())
                        .containsExactlyElementsOf(ROW_EMAILS);
                assertThat(iterations).allSatisfy(iteration -> assertThat(iteration.path("steps").valueStream().toList()).isNotEmpty());
            });
        });
    }

    private static String passedRun() {
        var ended = Instant.now();
        var step = new StepRun("Send POST /api/password-reset with the row's email address", List.of(),
                "HTTP 200 and a password-reset email is queued", "HTTP 200; the email was queued", TestStepResultStatus.SUCCESS, "",
                ended.minusSeconds(5), ended);
        return JsonMappers.toJson(new TestCaseRun(List.of(step), "", "", TestExecutionStatus.PASSED, "", List.of(),
                ended.minusSeconds(5), ended, null, null, null, null, List.of()));
    }

    // A test as Xray's GraphQL API returns it: one step and a dataset of one parameter in two rows, given in reverse order.
    private static JsonNode dataDrivenTest() {
        return readJson(jsonOf(Map.of(
                "issueId", TEST_ISSUE_ID,
                "steps", List.of(Map.of("id", "1", "action", "Send POST /api/password-reset with the row's email address",
                        "data", "email={{email}}", "result", "HTTP 200 and a password-reset email is queued")),
                "dataset", Map.of("parameters", List.of(Map.of("name", "email")), "rows", List.of(
                        Map.of("order", 1, "Values", List.of(ROW_EMAILS.getLast())),
                        Map.of("order", 0, "Values", List.of(ROW_EMAILS.getFirst())))),
                "jira", Map.of("summary", "Password reset email is sent for every registered address",
                        "labels", List.of("automated", EXECUTABLE_TEST_CASE_TYPE), "status", Map.of("name", "Ready")))));
    }
}
