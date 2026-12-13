// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.quaia.core.integration.ZephyrDouble.TestCase;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.stream.StreamSupport;

import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.integration.A2aTaskEvents.artifactLines;
import static org.quaia.core.integration.A2aTaskEvents.artifactText;
import static org.quaia.core.integration.A2aTaskEvents.readJson;
import static org.quaia.core.integration.A2aTaskEvents.taskIdOf;
import static org.quaia.integration.DesignScripts.STORY_ID;
import static org.quaia.integration.DesignScripts.TEST_CASE_NAMES;

/**
 * Full-stack integration test of design tasks that run at the same time on one agent with three task slots: each task must save, link and
 * report only its own test cases, account only its own model calls and stream only its own log lines.
 */
@Tag("integration")
@DisplayName("Test case design agent - concurrent tasks integration")
class TestCaseDesignConcurrencyIntegrationTest {
    private static final int DESIGNS = 3;
    private static final String RESULT_ARTIFACT = "agentExecutionResult";
    private static final String USAGE_ARTIFACT = "agentUsage";
    private static final String LOGS_ARTIFACT = "logs";

    private final CountDownLatch designsStarted = new CountDownLatch(DESIGNS);
    private final DesignAgentStack stack = new DesignAgentStack(Map.of("AGENT_MAX_CONCURRENT_TASKS", String.valueOf(DESIGNS)),
            designsStarted);

    @AfterEach
    void stopTheAgent() {
        stack.close();
    }

    @Test
    @DisplayName("Three designs of a story run at the same time, and each task's test cases, usage and logs are its own")
    void concurrentDesignsKeepTheirTestCasesUsageAndLogsApart() throws Exception {
        var designs = runDesignsAtOnce();

        var keysByTask = designs.stream().map(events -> readJson(artifactText(events, RESULT_ARTIFACT)).path("testCaseKeys").valueStream()
                .map(JsonNode::asText).toList()).toList();
        assertThat(keysByTask).allSatisfy(keys -> assertThat(keys).hasSize(TEST_CASE_NAMES.size()));
        var allKeys = keysByTask.stream().flatMap(List::stream).toList();
        assertThat(allKeys).as("no task reports another task's test case").doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(stack.zephyr.testCases().stream().map(TestCase::key).toList());
        assertThat(stack.zephyr.issueLinks()).filteredOn(link -> link.body().path("issueId").asLong() == STORY_ID)
                .extracting(link -> link.testCaseKey()).containsExactlyInAnyOrderElementsOf(allKeys);
        var usageByTask = designs.stream().map(TestCaseDesignConcurrencyIntegrationTest::requestsByOperation).toList();
        assertThat(usageByTask).as("every task accounts the model calls of one design").allSatisfy(usage ->
                assertThat(usage).isEqualTo(usageByTask.getFirst()));
        for (var events : designs) {
            var taskId = taskIdOf(events);
            assertThat(artifactLines(events, LOGS_ARTIFACT)).isNotEmpty()
                    .allSatisfy(line -> assertThat(line.path("taskId").asText(taskId)).isEqualTo(taskId));
        }
    }

    private List<List<JsonNode>> runDesignsAtOnce() throws Exception {
        try (var threads = newVirtualThreadPerTaskExecutor()) {
            var runs = new ArrayList<Future<List<JsonNode>>>();
            for (int design = 0; design < DESIGNS; design++) {
                runs.add(threads.submit(stack::runDesign));
            }
            var designs = new ArrayList<List<JsonNode>>();
            for (var run : runs) {
                designs.add(run.get(60, SECONDS));
            }
            return designs;
        }
    }

    private static Map<String, Integer> requestsByOperation(List<JsonNode> events) {
        var operations = readJson(artifactText(events, USAGE_ARTIFACT)).path("operations");
        return StreamSupport.stream(operations.spliterator(), false)
                .collect(toMap(operation -> operation.path("operation").asText(), operation -> operation.path("requests").asInt()));
    }
}
