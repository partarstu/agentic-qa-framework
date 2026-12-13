// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.integration;

import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.quaia.core.a2a.client.A2aAgentClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static java.util.stream.Collectors.toSet;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.orchestrator.integration.OrchestratorStack.INTERNAL_API_KEY;
import static org.quaia.orchestrator.integration.OrchestratorStack.NOTES_AGENT;
import static org.quaia.orchestrator.integration.OrchestratorStack.STORY_KEY;

/** The dashboard's login rate limit, the delegated tasks in its history and the history it keeps across a restart. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DashboardIntegrationTest {
    private static final int LOGIN_RATE_LIMIT_ATTEMPTS = 5;
    private static final String NOTES_TASK_NAME = "Summarize the notes of release 1.2 of PROJ-1";

    private OrchestratorStack stack;

    @BeforeAll
    void startTheStack() {
        stack = new OrchestratorStack();
    }

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @Test
    void login_shouldAnswer429WithRetryAfter_onceTheConfiguredAttemptsAreUsedUp() {
        stack.token();

        var statuses = IntStream.rangeClosed(0, LOGIN_RATE_LIMIT_ATTEMPTS).mapToObj(_ -> stack.login("wrong-password")).toList();

        assertThat(statuses.getLast().status()).isEqualTo(429);
        assertThat(statuses.subList(0, LOGIN_RATE_LIMIT_ATTEMPTS)).extracting(OrchestratorStack.Answer::status).isSubsetOf(401, 429);
        assertThat(Integer.parseInt(statuses.getLast().headers().get("retry-after").getFirst())).isPositive();
    }

    @Test
    void delegatedTasks_shouldBeInTheTaskHistoryOfTheDelegatedAgent_withTheUsageOfTheirAgentUsageArtifact() throws Exception {
        var client = new A2aAgentClient();
        var card = client.fetchCard("%s/a2a".formatted(stack.url()), Map.of("X-API-Key", INTERNAL_API_KEY), Duration.ofSeconds(5));
        for (int request = 0; request < 2; request++) {
            assertThat(delegate(client, card)).isEqualTo(TASK_STATE_COMPLETED.name());
        }

        var delegatedTasks = stack.tasks().stream().filter(task -> task.path("agentName").asText().equals(NOTES_AGENT)).toList();

        assertThat(stack.agents.get(NOTES_AGENT).sentMessages()).hasSize(2);
        assertThat(delegatedTasks).hasSize(2).allSatisfy(task -> {
            assertThat(task.path("status").asText()).isEqualTo("COMPLETED");
            assertThat(task.path("description").asText()).isEqualTo(NOTES_TASK_NAME);
            var usage = task.path("tokenUsage");
            assertThat(usage.path("operations").valueStream().map(operation -> operation.path("operation").asText()).collect(toSet()))
                    .isEqualTo(Set.of("summarize_sections", "summarize_release"));
            assertThat(usage.path("inputTokens").asInt()).isEqualTo(2100);
            assertThat(usage.path("cacheReadTokens").asInt()).isEqualTo(200);
            assertThat(usage.path("outputTokens").asInt()).isEqualTo(100);
        });
    }

    @Test
    @Order(Integer.MAX_VALUE)
    void taskHistory_shouldSurviveARestartOfTheOrchestrator_fromThePersistedState() {
        assertThat(stack.webhook("/new-requirements-available", Map.of("issueKey", STORY_KEY)).status()).isEqualTo(200);
        var finishedIds = stack.tasks().stream().filter(task -> Set.of("COMPLETED", "FAILED").contains(task.path("status").asText()))
                .map(task -> task.path("taskId").asText()).collect(toSet());
        assertThat(finishedIds).isNotEmpty();

        stack.restartOrchestrator();

        assertThat(stack.tasks().stream().map(task -> task.path("taskId").asText()).toList()).containsAll(finishedIds);
    }

    private static String delegate(A2aAgentClient client, AgentCard card) throws Exception {
        var request = Map.<String, Object>of("capability", "Summarize the release notes", "payload",
                Map.of("preconditions", List.of(), "steps", List.of(Map.of("stepDescription", "Submit"))), "timeoutSeconds", 60,
                "taskName", NOTES_TASK_NAME);
        var message = Message.builder().role(ROLE_USER).messageId(UUID.randomUUID().toString()).parts(new DataPart(request)).build();
        try (var stream = client.send(card, message, Map.of("X-API-Key", INTERNAL_API_KEY))) {
            var lastState = "";
            for (var event = stream.next(Duration.ofSeconds(5)); event.isPresent(); event = stream.next(Duration.ofSeconds(5))) {
                lastState = stateOf(event.get(), lastState);
            }
            return lastState;
        }
    }

    private static String stateOf(ClientEvent event, String previous) {
        if (event instanceof TaskUpdateEvent update && update.getUpdateEvent() instanceof TaskStatusUpdateEvent status) {
            return status.status().state().name();
        }
        return previous;
    }
}
