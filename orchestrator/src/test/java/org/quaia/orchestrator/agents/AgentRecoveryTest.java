// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.integration.A2aAgentDouble;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.a2aproject.sdk.spec.TransportProtocol.JSONRPC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.OFFLINE;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;

class AgentRecoveryTest {
    private static final Duration SHORT_DELAY = Duration.ofMillis(200);
    private static final Duration CARD_TIMEOUT = Duration.ofSeconds(120);
    private static final Instant QUEUED_AT = Instant.parse("2026-11-16T09:00:00Z");
    private static final Map<String, String> AGENT_AUTHORIZATION = Map.of("Authorization", "Bearer agent-token");

    private final OrchestratorConfig config = new OrchestratorConfig(environment(Map.of("AGENT_AUTH_TOKEN", "agent-token")));
    private final AgentRegistry registry = spy(new AgentRegistry());
    private final A2aAgentDouble agent = new A2aAgentDouble();
    private final A2aAgentClient client = spy(new A2aAgentClient());
    private final AgentDiscovery discovery = new AgentDiscovery(config, registry, client, mock(ErrorRecorder.class), Duration.ofHours(1));
    private final AtomicReference<Instant> now = new AtomicReference<>(QUEUED_AT);
    private final AgentRecovery recovery = new AgentRecovery(config, registry, discovery, client, now::get, SHORT_DELAY);

    @AfterEach
    void stopEverything() {
        recovery.close();
        discovery.close();
        agent.close();
    }

    @Test
    void limits_shouldBeADayToRecover_aMinuteBeforeTheNextAttempt_andTheTaskTimeoutForACancel() {
        assertThat(AgentRecovery.RECOVERY_LIMIT).isEqualTo(Duration.ofHours(24));
        assertThat(AgentRecovery.RETRY_DELAY).isEqualTo(Duration.ofSeconds(60));
        assertThat(AgentRecovery.CANCEL_TIMEOUT).isEqualTo(Duration.ofSeconds(500));
    }

    @Test
    void recoverNext_shouldMarkAnOfflineAgentAvailable_whenItsCardAnswersAgain() {
        var agentId = brokenAgent(OFFLINE);

        var messages = recoveringNext();

        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(recovery.queuedAgentIds()).isEmpty();
        assertThat(messages).containsExactly("Attempting to recover agent %s (reason: OFFLINE)...".formatted(agentId),
                "Agent %s is back online.".formatted(agentId), "Agent %s successfully recovered. Marking AVAILABLE.".formatted(agentId));
    }

    @Test
    void recoverNext_shouldQueueAnOfflineAgentAgain_whenItsCardStillDoesNotAnswer() {
        agent.failCardRequests(503);
        var agentId = brokenAgent(OFFLINE);

        var messages = recoveringNext();

        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(recovery.queuedAgentIds()).containsExactly(agentId);
        assertThat(messages).containsExactly("Attempting to recover agent %s (reason: OFFLINE)...".formatted(agentId),
                "Agent %s is still offline.".formatted(agentId),
                "Agent %s not recovered yet. Will retry in 60 seconds.".formatted(agentId));
    }

    @Test
    void recoverNext_shouldTakeTheAgentsInTheirOrder_andQueueAnUnrecoveredOneBehindTheOthers() {
        var unreachable = brokenAgentAt("http://localhost:%d".formatted(freePort()), OFFLINE);
        var reachable = brokenAgent(OFFLINE);

        assertThatCode(recovery::recoverNext).doesNotThrowAnyException();

        assertThat(registry.statusOf(reachable)).isEqualTo(BROKEN);
        assertThat(recovery.queuedAgentIds()).containsExactly(reachable, unreachable);

        assertThatCode(recovery::recoverNext).doesNotThrowAnyException();

        assertThat(registry.statusOf(reachable)).isEqualTo(AVAILABLE);
        assertThat(recovery.queuedAgentIds()).containsExactly(unreachable);
    }

    @Test
    void recoverNext_shouldRecoverAnAgentBrokenWithoutAReason_whenItsCardAnswers() {
        var agentId = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Agent"));
        registry.updateStatus(agentId, BROKEN);
        recovery.enqueue(agentId);

        var messages = recoveringNext();

        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(messages).containsExactly("Attempting to recover agent %s (reason: null)...".formatted(agentId),
                "Agent %s is responsive.".formatted(agentId), "Agent %s successfully recovered. Marking AVAILABLE.".formatted(agentId));
    }

    @Test
    void recoverNext_shouldCancelEveryStuckTaskWithTheAgentsToken_andMarkTheAgentAvailable_withoutAskingForItsCard() throws Exception {
        var agentId = stuckAgent("task-1", "task-2");

        var messages = recoveringNext();

        assertThat(agent.cancelledTaskIds()).containsExactly("task-1", "task-2");
        assertThat(agent.cancelHeaderValues("Authorization")).containsOnly("Bearer agent-token");
        verify(client).cancel(registry.cardOf(agentId).orElseThrow(), "task-1", AGENT_AUTHORIZATION, Duration.ofSeconds(500));
        assertThat(agent.cardRequestCount()).isZero();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(registry.stuckTaskIdsOf(agentId)).isEmpty();
        assertThat(messages).contains("Successfully cancelled stuck tasks ['task-1', 'task-2'] on agent %s.".formatted(agentId));
    }

    @Test
    void recoverNext_shouldMarkAStuckAgentAvailableAnyway_whenACancelFailsButItsCardAnswers() {
        agent.answerCancelsWith(TASK_STATE_WORKING);
        var agentId = stuckAgent("task-1", "task-2");

        var messages = recoveringNext();

        assertThat(agent.cancelledTaskIds()).containsExactly("task-1", "task-2");
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(messages).contains("""
                Could not cancel all of the tasks ['task-1', 'task-2'] on agent %s, but agent is responsive. \
                Marking as available anyway.""".formatted(agentId));
    }

    @Test
    void recoverNext_shouldTurnAStuckAgentOffline_andQueueItAgain_whenNeitherItsCancelNorItsCardAnswers() {
        var url = "http://localhost:%d".formatted(freePort());
        var agentId = registry.registerOrRefresh(url, cardAt(url));
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-1");
        recovery.enqueue(agentId);

        var messages = recoveringNext();

        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf(agentId).reason()).isEqualTo(OFFLINE);
        assertThat(recovery.queuedAgentIds()).containsExactly(agentId);
        assertThat(messages).contains("Agent %s is no longer reachable. Updating to OFFLINE.".formatted(agentId),
                "Agent %s not recovered yet. Will retry in 60 seconds.".formatted(agentId));
    }

    @Test
    void recoverNext_shouldRecoverAStuckAgentWithoutStuckTasks_whenItsCardAnswers() {
        var agentId = stuckAgent();

        var messages = recoveringNext();

        assertThat(agent.cancelledTaskIds()).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(messages).contains("Agent %s is responsive (no task ID to cancel).".formatted(agentId));
    }

    @Test
    void recoverNext_shouldQueueAStuckAgentWithoutStuckTasksAgain_keepingItsReason_whenItsCardDoesNotAnswer() {
        agent.failCardRequests(503);
        var agentId = stuckAgent();

        recoveringNext();

        assertThat(registry.brokenContextOf(agentId).reason()).isEqualTo(TASK_STUCK);
        assertThat(recovery.queuedAgentIds()).containsExactly(agentId);
    }

    @Test
    void recoverNext_shouldGiveUp_onAnAgentQueuedMoreThanADayAgo() {
        var agentId = brokenAgent(OFFLINE);
        now.set(QUEUED_AT.plus(Duration.ofHours(24)).plusMillis(1));

        var messages = recoveringNext();

        assertThat(agent.cardRequestCount()).isZero();
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(recovery.queuedAgentIds()).isEmpty();
        assertThat(messages).containsExactly("Gave up recovering agent %s after 24 hours.".formatted(agentId));
    }

    @Test
    void recoverNext_shouldStillRecover_anAgentQueuedExactlyADayAgo() {
        var agentId = brokenAgent(OFFLINE);
        now.set(QUEUED_AT.plus(Duration.ofHours(24)));

        recoveringNext();

        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
    }

    @Test
    void recoverNext_shouldSkipAnAgentThatNoLongerHasACard() {
        recovery.enqueue("gone-agent");

        var messages = recoveringNext();

        assertThat(recovery.queuedAgentIds()).isEmpty();
        assertThat(messages).containsExactly("Agent gone-agent no longer has a registered card. Skipping recovery.");
    }

    @Test
    void recoverNext_shouldFail_forAnAgentWhoseCardDeclaresNoInterface() {
        var agentId = registry.registerOrRefresh("http://agent-host:8009",
                AgentCard.builder(agent.cardNamed("Interfaceless Agent")).supportedInterfaces(List.of()).build());
        registry.updateStatus(agentId, BROKEN, OFFLINE, null);
        recovery.enqueue(agentId);

        assertThatThrownBy(recovery::recoverNext).isInstanceOf(IllegalStateException.class)
                .hasMessage("The card of agent %s declares no interface".formatted(agentId));
    }

    @Test
    void recoverNext_shouldPassAnErrorOnUnchanged() {
        var agentId = brokenAgent(OFFLINE);
        var error = new OutOfMemoryError("no memory left");
        doThrow(error).when(registry).brokenContextOf(agentId);

        assertThatThrownBy(recovery::recoverNext).isSameAs(error);
    }

    @Test
    void start_shouldLogTheFailureOfACheck_dropThatAgent_andGoOnWithTheNextOne() {
        var failingId = registry.registerOrRefresh("http://agent-host:8009",
                AgentCard.builder(agent.cardNamed("Interfaceless Agent")).supportedInterfaces(List.of()).build());
        registry.updateStatus(failingId, BROKEN, OFFLINE, null);
        var recoveredId = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Agent"));
        registry.updateStatus(recoveredId, BROKEN, OFFLINE, null);
        var recovered = new CountDownLatch(1);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            recovered.countDown();
            return null;
        }).when(registry).updateStatus(recoveredId, AVAILABLE);
        recovery.enqueue(failingId);
        recovery.enqueue(recoveredId);

        var messages = loggedMessagesOf(AgentRecovery.class, () -> {
            recovery.start();
            assertThatCode(() -> assertThat(recovered.await(10, SECONDS)).isTrue()).doesNotThrowAnyException();
        });

        assertThat(recovery.queuedAgentIds()).isEmpty();
        assertThat(registry.statusOf(failingId)).isEqualTo(BROKEN);
        assertThat(messages).containsSubsequence("Starting broken agent recovery task.",
                "Attempting to recover agent %s (reason: OFFLINE)...".formatted(failingId), "Error in broken agent recovery task.",
                "Agent %s successfully recovered. Marking AVAILABLE.".formatted(recoveredId));
    }

    @Test
    void start_shouldEndEveryRecovery_whenACheckThrowsAnError() {
        var failingId = brokenAgent(OFFLINE);
        doThrow(new OutOfMemoryError("no memory left")).when(registry).brokenContextOf(failingId);
        var waitingId = brokenAgentAt(agent.baseUrl().replace("localhost", "127.0.0.1"), OFFLINE);

        var messages = loggedMessagesOf(AgentRecovery.class, () -> {
            recovery.start();
            assertThatCode(() -> verify(client, after(500).never()).fetchCard(anyString(), anyMap(), any())).doesNotThrowAnyException();
        });

        assertThat(messages).containsExactly("Starting broken agent recovery task.", "Error in broken agent recovery task.");
        assertThat(recovery.queuedAgentIds()).containsExactly(waitingId);
    }

    @Test
    void start_shouldCheckAnUnrecoveredAgentAgain_afterTheRetryDelay() throws Exception {
        var url = "http://localhost:%d".formatted(freePort());
        var agentId = brokenAgentAt(url, OFFLINE);

        recovery.start();

        verify(client, timeout(10_000).atLeast(2)).fetchCard(url, Map.of(), CARD_TIMEOUT);
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
    }

    @Test
    void start_shouldRecoverTheAgentsQueuedBehindAnUnrecoveredOne_beforeItsRetryDelayHasPassed() throws Exception {
        var goneUrl = "http://localhost:%d".formatted(freePort());
        var unreachable = registry.registerOrRefresh(goneUrl, cardAt(goneUrl));
        registry.updateStatus(unreachable, BROKEN, OFFLINE, null);
        var reachable = registry.registerOrRefresh(agent.baseUrl(), cardAt(agent.baseUrl()));
        registry.updateStatus(reachable, BROKEN, OFFLINE, null);
        var recovered = new CountDownLatch(1);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            recovered.countDown();
            return null;
        }).when(registry).updateStatus(reachable, AVAILABLE);
        try (var slowRetries = new AgentRecovery(config, registry, discovery, client, now::get, Duration.ofHours(1))) {
            slowRetries.enqueue(unreachable);
            slowRetries.enqueue(reachable);

            slowRetries.start();

            assertThat(recovered.await(10, SECONDS)).isTrue();
            assertThat(slowRetries.queuedAgentIds()).containsExactly(unreachable);
        }
    }

    @Test
    void close_shouldInterruptARecoveryInProgress_andStopTheWorker() throws Exception {
        agent.serveCard(agent.cardNamed("Slow Agent"), Duration.ofSeconds(30));
        var agentId = brokenAgent(OFFLINE);
        var fetching = new CountDownLatch(1);
        doAnswer(invocation -> {
            fetching.countDown();
            return invocation.callRealMethod();
        }).when(client).fetchCard(anyString(), anyMap(), any());
        recovery.start();
        assertThat(fetching.await(10, SECONDS)).isTrue();
        var closing = System.nanoTime();

        recovery.close();

        assertThat(Duration.ofNanos(System.nanoTime() - closing)).isLessThan(Duration.ofSeconds(5));
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(recovery.queuedAgentIds()).isEmpty();
        verify(client, never()).cancel(any(), anyString(), anyMap(), any());
        verify(client).fetchCard(agent.baseUrl(), Map.of(), CARD_TIMEOUT);
    }

    private String brokenAgent(BrokenReason reason) {
        return brokenAgentAt(agent.baseUrl(), reason);
    }

    private String brokenAgentAt(String url, BrokenReason reason) {
        var agentId = registry.registerOrRefresh(url, cardAt(url));
        registry.updateStatus(agentId, BROKEN, reason, null);
        recovery.enqueue(agentId);
        return agentId;
    }

    private String stuckAgent(String... stuckTaskIds) {
        var agentId = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Agent"));
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, null);
        for (var taskId : stuckTaskIds) {
            registry.updateStatus(agentId, BROKEN, TASK_STUCK, taskId);
        }
        recovery.enqueue(agentId);
        return agentId;
    }

    private List<String> recoveringNext() {
        return loggedMessagesOf(AgentRecovery.class, () -> assertThatCode(recovery::recoverNext).doesNotThrowAnyException());
    }

    private AgentCard cardAt(String url) {
        return AgentCard.builder(agent.cardNamed("Agent")).supportedInterfaces(List.of(new AgentInterface(JSONRPC.asString(), url)))
                .build();
    }
}
