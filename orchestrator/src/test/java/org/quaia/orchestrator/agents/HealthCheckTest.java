// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.integration.A2aAgentDouble;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.TransportProtocol.JSONRPC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.a2a.AgentCardProducer.TASK_CAPACITY_EXTENSION_URI;
import static org.quaia.core.a2a.AgentCardProducer.TASK_CAPACITY_PARAM;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.OFFLINE;

@ExtendWith(MockitoExtension.class)
class HealthCheckTest {
    private static final Duration NO_PERIODIC_CHECK = Duration.ofHours(1);
    private static final Duration SHORT_INTERVAL = Duration.ofMillis(20);

    private final OrchestratorConfig config = new OrchestratorConfig(environment(Map.of()));
    private final AgentRegistry registry = new AgentRegistry();
    private final A2aAgentDouble agent = new A2aAgentDouble();
    @Mock
    private ErrorRecorder errors;
    private AgentDiscovery discovery;
    private AgentRecovery recovery;
    private HealthCheck healthCheck;

    @BeforeEach
    void createDiscoveryAndRecovery() {
        discovery = spy(new AgentDiscovery(config, registry, new A2aAgentClient(), errors, NO_PERIODIC_CHECK));
        recovery = new AgentRecovery(config, registry, discovery, new A2aAgentClient());
    }

    @AfterEach
    void stopEverything() {
        if (healthCheck != null) {
            healthCheck.close();
        }
        recovery.close();
        discovery.close();
        agent.close();
    }

    @Test
    void checkAgents_shouldMarkAnUnreachableIdleAgentBrokenOffline_andQueueItForRecovery() {
        var url = "http://localhost:%d".formatted(freePort());
        var agentId = registry.registerOrRefresh(url, cardAt(url));

        var messages = loggedMessagesOf(HealthCheck.class,
                () -> assertThatCode(() -> checking(registry).checkAgents()).doesNotThrowAnyException());

        assertThat(registry.contains(agentId)).isTrue();
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf(agentId).reason()).isEqualTo(OFFLINE);
        assertThat(recovery.queuedAgentIds()).containsExactly(agentId);
        assertThat(messages)
                .containsExactly("Health check: agent %s at %s is unreachable. Marking BROKEN (OFFLINE).".formatted(agentId, url));
    }

    @Test
    void checkAgents_shouldLeaveAReachableAgentAvailable_andQueueNothing() throws Exception {
        var agentId = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Healthy Agent"));

        checking(registry).checkAgents();

        assertThat(agent.cardRequestCount()).isOne();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(recovery.queuedAgentIds()).isEmpty();
    }

    @Test
    void checkAgents_shouldNeitherProbeNorChange_aBusyOrABrokenAgent() throws Exception {
        var busy = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Busy Agent"));
        registry.reserveTask(busy, "task-1");
        var brokenUrl = agent.baseUrl().replace("localhost", "127.0.0.1");
        var broken = registry.registerOrRefresh(brokenUrl, cardAt(brokenUrl));
        registry.updateStatus(broken, BROKEN, OFFLINE, null);

        checking(registry).checkAgents();

        assertThat(agent.cardRequestCount()).isZero();
        assertThat(registry.statusOf(busy)).isEqualTo(BUSY);
        assertThat(registry.statusOf(broken)).isEqualTo(BROKEN);
        assertThat(recovery.queuedAgentIds()).isEmpty();
    }

    @Test
    void checkAgents_shouldNotProbeAnAgentRunningATask_belowItsCapacity() throws Exception {
        var capacity = AgentExtension.builder().uri(TASK_CAPACITY_EXTENSION_URI).params(Map.of(TASK_CAPACITY_PARAM, 4)).required(false)
                .build();
        var card = AgentCard.builder(agent.cardNamed("Release Notes Agent"))
                .capabilities(AgentCapabilities.builder().streaming(true).extensions(List.of(capacity)).build())
                .build();
        var agentId = registry.registerOrRefresh(agent.baseUrl(), card);
        registry.reserveTask(agentId, "task-1");

        checking(registry).checkAgents();

        assertThat(agent.cardRequestCount()).isZero();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
    }

    @Test
    void checkAgents_shouldLeaveAnAgentWhoseCardHasNoInterface() throws Exception {
        var agentId = registry.registerOrRefresh("http://agent-host:8009",
                AgentCard.builder(agent.cardNamed("Interfaceless Agent")).supportedInterfaces(List.of()).build());

        checking(registry).checkAgents();

        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(recovery.queuedAgentIds()).isEmpty();
    }

    @Test
    void checkAgents_shouldLeaveAnUnreachableAgent_thatStartedATaskDuringTheProbe() throws Exception {
        var url = "http://localhost:%d".formatted(freePort());
        var agentId = registry.registerOrRefresh(url, cardAt(url));
        doAnswer(invocation -> {
            var reachability = invocation.callRealMethod();
            registry.reserveTask(agentId, "task-1");
            return reachability;
        }).when(discovery).reachabilityOf(any());

        var messages = loggedMessagesOf(HealthCheck.class,
                () -> assertThatCode(() -> checking(registry).checkAgents()).doesNotThrowAnyException());

        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
        assertThat(recovery.queuedAgentIds()).isEmpty();
        assertThat(messages).isEmpty();
    }

    @Test
    void checkPeriodically_shouldRecordTheFailure() {
        var failure = new IllegalStateException("registry unavailable");

        checking(registryFailingWith(failure)).checkPeriodically();

        verify(errors).record("An error occurred during periodic agent health check: registry unavailable", null, null, failure);
    }

    @Test
    void checkPeriodically_shouldRethrowAnError_afterRecordingIt() {
        var error = new OutOfMemoryError("no memory left");

        assertThatThrownBy(checking(registryFailingWith(error))::checkPeriodically).isSameAs(error);

        verify(errors).record("An error occurred during periodic agent health check: no memory left", null, null, error);
    }

    @Test
    void start_shouldCheckAgainAfterEachInterval_whileTheIntervalIsAMinuteByDefault() throws Exception {
        registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Healthy Agent"));
        healthCheck = new HealthCheck(registry, discovery, recovery, errors, SHORT_INTERVAL);

        healthCheck.start();

        verify(discovery, timeout(5000).atLeast(3)).reachabilityOf(any());
        assertThat(HealthCheck.CHECK_INTERVAL).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void close_shouldStopTheChecks_andInterruptACheckInProgress() throws Exception {
        var url = "http://localhost:%d".formatted(freePort());
        var agentId = registry.registerOrRefresh(url, cardAt(url));
        var probing = new CountDownLatch(1);
        var probeInterrupted = new CountDownLatch(1);
        doAnswer(_ -> {
            probing.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                probeInterrupted.countDown();
                throw e;
            }
            throw new IllegalStateException("The probe was not interrupted");
        }).when(discovery).reachabilityOf(any());
        healthCheck = new HealthCheck(registry, discovery, recovery, errors, SHORT_INTERVAL);
        healthCheck.start();
        assertThat(probing.await(10, SECONDS)).isTrue();

        healthCheck.close();

        assertThat(probeInterrupted.getCount()).isZero();
        verify(discovery, after(200).times(1)).reachabilityOf(any());
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        verifyNoInteractions(errors);
    }

    private HealthCheck checking(AgentRegistry checkedRegistry) {
        healthCheck = new HealthCheck(checkedRegistry, discovery, recovery, errors, NO_PERIODIC_CHECK);
        return healthCheck;
    }

    private AgentCard cardAt(String url) {
        return AgentCard.builder(agent.cardNamed("Agent")).supportedInterfaces(List.of(new AgentInterface(JSONRPC.asString(), url)))
                .build();
    }

    private static AgentRegistry registryFailingWith(Throwable failure) {
        var failingRegistry = mock(AgentRegistry.class);
        when(failingRegistry.allCards()).thenThrow(failure);
        return failingRegistry;
    }
}
