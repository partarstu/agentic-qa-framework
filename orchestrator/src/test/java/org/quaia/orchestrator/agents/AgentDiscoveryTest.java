// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import dev.langchain4j.model.chat.ChatModel;
import io.avaje.inject.BeanScope;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.AgentConfig;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.integration.A2aAgentDouble;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer;
import org.quaia.orchestrator.OrchestratorServer.BackgroundLoop;
import org.quaia.orchestrator.agents.AgentDiscovery.DiscoveryReport;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.spec.TransportProtocol.JSONRPC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.A2aTestClient.freePort;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.OFFLINE;

@ExtendWith(MockitoExtension.class)
class AgentDiscoveryTest {
    private static final String LOCALHOST = "http://localhost";
    private static final Duration NO_PERIODIC_RUN = Duration.ofHours(1);
    private static final Duration SHORT_INTERVAL = Duration.ofMillis(20);
    private static final String INCOMPLETE_CONFIGURATION =
            "Agent discovery configuration is incomplete. Please set both AGENT_DISCOVERY_HOSTS and AGENT_DISCOVERY_PORTS.";

    private final AgentRegistry registry = new AgentRegistry();
    private final A2aAgentDouble agent = new A2aAgentDouble();
    @Mock
    private ErrorRecorder errors;
    private AgentDiscovery discovery;

    @AfterEach
    void stopDiscoveryAndAgent() {
        if (discovery != null) {
            discovery.close();
        }
        agent.close();
    }

    @Test
    void serverStart_shouldRunTheFirstDiscovery_withEveryBackgroundLoopOfTheModulesScope() {
        var config = startableWith(Map.of("PORT", String.valueOf(freePort()), "AGENT_DISCOVERY_PORTS", ""));
        var modelFactory = mock(ModelFactory.class);
        var model = new GenAiModel(mock(ChatModel.class));
        lenient().when(modelFactory.getModel(anyString(), any(), any())).thenReturn(model);
        lenient().when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(model);
        try (var scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                .bean(ModelFactory.class, modelFactory).build()) {
            var messages = loggedMessagesOf(AgentDiscovery.class, () -> scope.get(OrchestratorServer.class).start());

            assertThat(scope.list(BackgroundLoop.class)).<Class<?>>extracting(BackgroundLoop::getClass)
                    .containsExactlyInAnyOrder(AgentDiscovery.class, AgentRecovery.class, HealthCheck.class);
            assertThat(messages).containsExactly("Starting initial agent discovery...", INCOMPLETE_CONFIGURATION,
                    "Initial agent discovery finished.");
        }
    }

    @Test
    void timeouts_shouldBeTheCardAndReachabilityTimeoutsOfTheTwin_andTheIntervalItsPeriod() throws Exception {
        var client = spy(new A2aAgentClient());
        discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registry, client, errors, NO_PERIODIC_RUN);

        discovery.fetchCard(agent.baseUrl());
        discovery.reachabilityOf(new LinkedHashMap<>(Map.of("agent-1", agent.baseUrl())));

        verify(client).fetchCard(agent.baseUrl(), Map.of(), Duration.ofSeconds(120));
        verify(client).isReachable(agent.baseUrl(), Duration.ofSeconds(10));
        assertThat(AgentDiscovery.DISCOVERY_INTERVAL).isEqualTo(Duration.ofSeconds(300));
    }

    @Nested
    class Candidates {
        @Test
        void candidates_shouldCombineEveryHostWithEveryPortOfTheRange_eachUrlOnce() {
            var candidates = discovering(" http://agent-a , http://agent-b,http://agent-a", "8001-8002").candidates();

            assertThat(candidates)
                    .containsExactly("http://agent-a:8001", "http://agent-a:8002", "http://agent-b:8001", "http://agent-b:8002");
        }

        @Test
        void candidates_shouldSkipTheBlankHostsOfTheList() {
            var candidates = discovering("http://agent-a, ,,http://agent-b,", "8001-8001").candidates();

            assertThat(candidates).containsExactly("http://agent-a:8001", "http://agent-b:8001");
        }

        @ParameterizedTest
        @ValueSource(strings = {"8001", " 8001 ", "08001"})
        void candidates_shouldProbeTheOnePort_whenThePortsAreASinglePort(String ports) {
            var candidates = discovering("http://agent-a, http://agent-b", ports).candidates();

            assertThat(candidates).containsExactly("http://agent-a:8001", "http://agent-b:8001");
        }

        @ParameterizedTest
        @ValueSource(strings = {" 8001 - 8002 ", "08001-08002"})
        void candidates_shouldReadThePortsOfTheRange_withSpacesOrLeadingZeros(String ports) {
            var candidates = discovering("http://agent-a", ports).candidates();

            assertThat(candidates).containsExactly("http://agent-a:8001", "http://agent-a:8002");
        }

        @ParameterizedTest
        @CsvSource({"'', 8001-8002", "http://agent-a, ''"})
        void candidates_shouldBeNone_andSayTheConfigurationIsIncomplete_whenTheHostsOrThePortsAreBlank(String hosts, String ports) {
            var candidates = new AtomicReference<List<String>>();

            var messages = loggedMessagesOf(AgentDiscovery.class, () -> candidates.set(discovering(hosts, ports).candidates()));

            assertThat(candidates.get()).isEmpty();
            assertThat(messages).containsExactly(INCOMPLETE_CONFIGURATION);
        }

        @ParameterizedTest
        @ValueSource(strings = {"8001-8002-8003", "a-b", "a", "80.1", "8001-", "-8001", "80.1-8002", "8_001-8002", "8001-8_002",
                "99999999999-8001"})
        void candidates_shouldBeNone_andLogTheErrorLine_whenThePortRangeIsInvalid(String ports) {
            var candidates = new AtomicReference<List<String>>();

            var messages = loggedMessagesOf(AgentDiscovery.class, () -> candidates.set(discovering("http://agent-a", ports).candidates()));

            assertThat(candidates.get()).isEmpty();
            assertThat(messages).containsExactly(
                    "Invalid port range format for AGENT_DISCOVERY_PORTS: '%s'. Expected a port or a range 'start-end', e.g., '8001' or '8001-8010'."
                            .formatted(ports));
        }

        @ParameterizedTest
        @ValueSource(strings = {"8002-8001", "8001 -08000"})
        void candidates_shouldBeNone_andWarn_whenTheRangeEndsBeforeItStarts(String ports) {
            var candidates = new AtomicReference<List<String>>();

            var messages = loggedMessagesOf(AgentDiscovery.class, () -> candidates.set(discovering("http://agent-a", ports).candidates()));

            assertThat(candidates.get()).isEmpty();
            assertThat(messages).containsExactly("No agent URLs were generated for discovery.");
        }
    }

    @Nested
    class Discovery {
        @Test
        void discover_shouldRegisterTheCardOfANewAgent_andLogEveryStep() {
            var url = agent.baseUrl();
            var discovered = new AtomicBoolean();

            var messages = loggedMessagesOf(AgentDiscovery.class,
                    () -> assertThatCode(() -> discovered.set(discovering(LOCALHOST, agentPorts()).discover())).doesNotThrowAnyException());

            var agentId = registry.agentIdByUrl(url).orElseThrow();
            assertThat(discovered).isTrue();
            assertThat(registry.cardOf(agentId)).hasValueSatisfying(card -> assertThat(card.name()).isEqualTo("Test Agent"));
            assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
            assertThat(registry.discoveryUrlOf(agentId)).contains(url);
            assertThat(messages).containsExactly("Attempting to retrieve agent card from %s/.well-known/agent-card.json".formatted(url),
                    "Successfully retrieved and registered the agent card for 'Test Agent'.",
                    "Discovered and registered agent %s with URL: %s".formatted(agentId, url));
        }

        @Test
        void discover_shouldTakeOverTheChangedCardOfAKnownIdleAgent_keepingItsId() throws Exception {
            var agentId = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("UI Test Execution Agent (supervised)"));

            var messages = loggedMessagesOf(AgentDiscovery.class,
                    () -> assertThatCode(() -> discovering(LOCALHOST, agentPorts()).discover()).doesNotThrowAnyException());

            assertThat(agent.cardRequestCount()).isOne();
            assertThat(registry.allCards()).containsOnlyKeys(agentId);
            assertThat(registry.nameOf(agentId)).isEqualTo("Test Agent");
            assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
            assertThat(messages).contains("The card of agent %s changed; registered 'Test Agent' version 1.0.0.".formatted(agentId));
        }

        @Test
        void discover_shouldKeepTheCardOfAKnownAgent_whileItRunsATask() throws Exception {
            var agentId = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("UI Test Execution Agent (supervised)"));
            registry.reserveTask(agentId, "task-1");

            discovering(LOCALHOST, agentPorts()).discover();

            assertThat(registry.nameOf(agentId)).isEqualTo("UI Test Execution Agent (supervised)");
            assertThat(registry.runningTasksOf(agentId)).containsExactly("task-1");
        }

        @Test
        void discover_shouldRegisterNothing_andWarn_whenTheAgentAnswersWithoutACard() {
            agent.failCardRequests(503);

            var messages = loggedMessagesOf(AgentDiscovery.class,
                    () -> assertThatCode(() -> discovering(LOCALHOST, agentPorts()).discover()).doesNotThrowAnyException());

            assertThat(registry.isEmpty()).isTrue();
            assertThat(messages.getLast())
                    .startsWith("Could not retrieve agent card from %s/.well-known/agent-card.json. Error: ".formatted(agent.baseUrl()));
        }

        @Test
        void discover_shouldRegisterNothing_andWarn_whenNoAgentListensOnTheCandidate() {
            var port = freePort();
            var ports = "%d-%d".formatted(port, port);

            var messages = loggedMessagesOf(AgentDiscovery.class,
                    () -> assertThatCode(() -> discovering(LOCALHOST, ports).discover()).doesNotThrowAnyException());

            assertThat(registry.isEmpty()).isTrue();
            assertThat(messages.getLast())
                    .startsWith("Could not retrieve agent card from http://localhost:%d/.well-known/agent-card.json. Error: "
                            .formatted(port));
        }

        @Test
        void discover_shouldRegisterTheAgentUnderTheUrlItWasReachedOn_changingNothingElseOfItsCard() throws Exception {
            var reachedUrl = agent.baseUrl();
            var advertisedUrl = reachedUrl.replace("localhost", "127.0.0.1");
            agent.serveCard(cardWithEveryFieldAt(advertisedUrl));
            var servedCard = new A2aAgentClient().fetchCard(reachedUrl, Map.of(), Duration.ofSeconds(10));

            var messages = loggedMessagesOf(AgentDiscovery.class,
                    () -> assertThatCode(() -> discovering(LOCALHOST, agentPorts()).discover()).doesNotThrowAnyException());

            var agentId = registry.agentIdByUrl(reachedUrl).orElseThrow();
            assertThat(registry.discoveryUrlOf(agentId)).contains(reachedUrl);
            assertThat(JsonUtil.toJson(registry.cardOf(agentId).orElseThrow()))
                    .isEqualTo(JsonUtil.toJson(servedCard).replace(advertisedUrl, reachedUrl));
            assertThat(messages).contains("Rewrote advertised agent URL %s to reached URL %s.".formatted(advertisedUrl, reachedUrl));
        }

        @Test
        void discover_shouldSkipACardWithoutAnInterface_andWarn() {
            agent.serveCard(AgentCard.builder(agent.cardNamed("Interfaceless Agent")).supportedInterfaces(List.of()).build());

            var messages = loggedMessagesOf(AgentDiscovery.class,
                    () -> assertThatCode(() -> discovering(LOCALHOST, agentPorts()).discover()).doesNotThrowAnyException());

            assertThat(registry.isEmpty()).isTrue();
            assertThat(messages).contains(
                    "The agent card from %s declares no interface, so the agent is not registered.".formatted(agent.baseUrl()));
        }

        @Test
        void discover_shouldProbeEveryCandidateAtOnce() throws Exception {
            agent.serveCard(agent.cardNamed("Slow Agent"), Duration.ofSeconds(1));
            var started = System.nanoTime();

            discovering("http://localhost,http://127.0.0.1", agentPorts()).discover();

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1900));
            assertThat(registry.allCards()).hasSize(2);
        }

        @Test
        void runs_shouldRegisterAnAgentOnce_whenTheStartPeriodicAndManualRunsOverlap() throws Exception {
            agent.serveCard(agent.cardNamed("Slow Agent"), Duration.ofMillis(300));
            var overlappingDiscovery = discovering(LOCALHOST, agentPorts());

            try (var executor = newVirtualThreadPerTaskExecutor()) {
                var runs = List.of(executor.submit(overlappingDiscovery::discover), executor.submit(overlappingDiscovery::runManually),
                        executor.submit(overlappingDiscovery::discover));
                for (var run : runs) {
                    run.get(10, SECONDS);
                }
            }

            assertThat(registry.allCards()).hasSize(1);
        }
    }

    @Nested
    class StartAndPeriodicRuns {
        @Test
        void start_shouldRunTheFirstDiscoveryBeforeItReturns_andLogIt() {
            var messages = loggedMessagesOf(AgentDiscovery.class, () -> discovering(LOCALHOST, agentPorts()).start());

            assertThat(registry.agentIdByUrl(agent.baseUrl())).isPresent();
            assertThat(messages.getFirst()).isEqualTo("Starting initial agent discovery...");
            assertThat(messages.getLast()).isEqualTo("Initial agent discovery finished.");
        }

        @Test
        void start_shouldRecordTheFailure_andStillRunPeriodically_whenTheFirstDiscoveryFails() {
            var failure = new IllegalStateException("registry unavailable");
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registryFailingWith(failure), new A2aAgentClient(), errors,
                    SHORT_INTERVAL);

            discovery.start();

            verify(errors).record("Initial agent discovery failed: registry unavailable", null, null, failure);
            verify(errors, timeout(5000)).record("An error occurred during periodic agent discovery: registry unavailable", null, null,
                    failure);
        }

        @Test
        void start_shouldRethrowAnError_afterRecordingIt() {
            var error = new OutOfMemoryError("no memory left");
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registryFailingWith(error), new A2aAgentClient(), errors,
                    NO_PERIODIC_RUN);

            assertThatThrownBy(discovery::start).isSameAs(error);

            verify(errors).record("Initial agent discovery failed: no memory left", null, null, error);
        }

        @Test
        void start_shouldEndInACancellation_keepingTheInterrupt_whenInterruptedWhileFetchingACard() throws Exception {
            agent.serveCard(agent.cardNamed("Slow Agent"), Duration.ofSeconds(30));
            var fetching = new CountDownLatch(1);
            var client = spy(new A2aAgentClient());
            doAnswer(invocation -> {
                fetching.countDown();
                return invocation.callRealMethod();
            }).when(client).fetchCard(anyString(), anyMap(), any());
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registry, client, errors, NO_PERIODIC_RUN);
            var outcome = new CompletableFuture<RuntimeException>();
            var keptInterrupt = new AtomicBoolean();

            var starting = Thread.ofVirtual().start(() -> {
                try {
                    discovery.start();
                } catch (RuntimeException e) {
                    keptInterrupt.set(Thread.currentThread().isInterrupted());
                    outcome.complete(e);
                }
            });
            assertThat(fetching.await(10, SECONDS)).isTrue();
            starting.interrupt();

            assertThat(outcome.get(10, SECONDS)).isInstanceOf(CancellationException.class)
                    .hasMessage("The initial agent discovery was interrupted");
            assertThat(keptInterrupt).isTrue();
            assertThat(registry.isEmpty()).isTrue();
            verifyNoInteractions(errors);
        }

        @Test
        void discoverPeriodically_shouldRegisterTheNewAgents_andLogTheRun() {
            var messages = loggedMessagesOf(AgentDiscovery.class, () -> discovering(LOCALHOST, agentPorts()).discoverPeriodically());

            assertThat(registry.agentIdByUrl(agent.baseUrl())).isPresent();
            assertThat(messages.getFirst()).isEqualTo("Starting periodic agent discovery...");
            assertThat(messages.getLast()).isEqualTo("Periodic agent discovery finished.");
        }

        @Test
        void discoverPeriodically_shouldRecordTheFailure() {
            var failure = new IllegalStateException("registry unavailable");
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registryFailingWith(failure), new A2aAgentClient(), errors,
                    NO_PERIODIC_RUN);

            discovery.discoverPeriodically();

            verify(errors).record("An error occurred during periodic agent discovery: registry unavailable", null, null, failure);
        }

        @Test
        void discoverPeriodically_shouldRethrowAnError_afterRecordingIt() {
            var error = new OutOfMemoryError("no memory left");
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registryFailingWith(error), new A2aAgentClient(), errors,
                    NO_PERIODIC_RUN);

            assertThatThrownBy(discovery::discoverPeriodically).isSameAs(error);

            verify(errors).record("An error occurred during periodic agent discovery: no memory left", null, null, error);
        }

        @Test
        void start_shouldDiscoverAgainAfterEachInterval() throws Exception {
            agent.failCardRequests(503);
            var client = spy(new A2aAgentClient());
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registry, client, errors, SHORT_INTERVAL);

            discovery.start();

            verify(client, timeout(5000).atLeast(3)).fetchCard(agent.baseUrl(), Map.of(), Duration.ofSeconds(120));
        }

        @Test
        void close_shouldStopThePeriodicRuns_andInterruptARunInProgress() throws Exception {
            agent.failCardRequests(503);
            var fetches = new AtomicInteger();
            var periodicFetchWaiting = new CountDownLatch(1);
            var periodicFetchInterrupted = new CountDownLatch(1);
            var client = spy(new A2aAgentClient());
            doAnswer(invocation -> {
                if (fetches.incrementAndGet() == 1) {
                    return invocation.callRealMethod();
                }
                periodicFetchWaiting.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    periodicFetchInterrupted.countDown();
                    throw e;
                }
                throw new IllegalStateException("The fetch was not interrupted");
            }).when(client).fetchCard(anyString(), anyMap(), any());
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registry, client, errors, SHORT_INTERVAL);
            discovery.start();
            assertThat(periodicFetchWaiting.await(10, SECONDS)).isTrue();
            var closing = System.nanoTime();

            discovery.close();

            assertThat(Duration.ofNanos(System.nanoTime() - closing)).isLessThan(Duration.ofSeconds(5));
            assertThat(periodicFetchInterrupted.getCount()).isZero();
            verify(client, after(200).times(2)).fetchCard(anyString(), anyMap(), any());
            assertThat(registry.isEmpty()).isTrue();
            verifyNoInteractions(errors);
        }
    }

    @Nested
    class ManualRun {
        @Test
        void runManually_shouldReviveTheReachableBrokenAgents_andRemoveTheUnreachableIdleOnes() {
            var upBroken = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Up Agent"));
            registry.updateStatus(upBroken, BROKEN, OFFLINE, null);
            var port = freePort();
            var downIdle = registerAt("http://localhost:%d".formatted(port), "Down Agent");
            var downBusy = registerAt("http://127.0.0.1:%d".formatted(port), "Busy Agent");
            registry.reserveTask(downBusy, "task-1");
            var report = new AtomicReference<DiscoveryReport>();

            var messages = loggedMessagesOf(AgentDiscovery.class, () -> report.set(discovering(LOCALHOST, agentPorts()).runManually()));

            assertThat(report.get()).isEqualTo(new DiscoveryReport("1 agents reachable, 1 unreachable agents removed", 1, 1));
            assertThat(registry.statusOf(upBroken)).isEqualTo(AVAILABLE);
            assertThat(registry.contains(downIdle)).isFalse();
            assertThat(registry.statusOf(downBusy)).isEqualTo(BUSY);
            assertThat(messages).contains("Agent %s is reachable again; marked AVAILABLE.".formatted(upBroken),
                    "Removed unreachable agent %s.".formatted(downIdle));
        }

        @Test
        void runManually_shouldRegisterTheNewAgents_beforeItProbesTheRegisteredOnes() {
            var report = discovering(LOCALHOST, agentPorts()).runManually();

            assertThat(report).isEqualTo(new DiscoveryReport("1 agents reachable, 0 unreachable agents removed", 1, 0));
            assertThat(registry.agentIdByUrl(agent.baseUrl())).isPresent();
        }

        @Test
        void runManually_shouldCountAProbeThatFailsAsUnreachable() {
            try (var failingAgent = new A2aAgentDouble()) {
                var healthy = registry.registerOrRefresh(agent.baseUrl(), agent.cardNamed("Healthy Agent"));
                var failing = registry.registerOrRefresh(failingAgent.baseUrl(), failingAgent.cardNamed("Failing Agent"));
                failingAgent.failCardRequests(500);

                var report = discovering(LOCALHOST, agentPorts()).runManually();

                assertThat(report).isEqualTo(new DiscoveryReport("1 agents reachable, 1 unreachable agents removed", 1, 1));
                assertThat(registry.contains(healthy)).isTrue();
                assertThat(registry.contains(failing)).isFalse();
            }
        }

        @Test
        void runManually_shouldRemoveAnAgentWhoseCardHasNoInterface_asUnreachable() {
            agent.failCardRequests(503);
            var interfaceless = registry.registerOrRefresh("http://agent-host:8009",
                    AgentCard.builder(agent.cardNamed("Interfaceless Agent")).supportedInterfaces(List.of()).build());

            var report = discovering(LOCALHOST, agentPorts()).runManually();

            assertThat(report).isEqualTo(new DiscoveryReport("0 agents reachable, 1 unreachable agents removed", 0, 1));
            assertThat(registry.contains(interfaceless)).isFalse();
        }

        @Test
        void runManually_shouldReportThatTheDiscoveryIsNotConfigured_leavingTheRegisteredAgentsAlone() {
            var unreachable = registerAt("http://localhost:%d".formatted(freePort()), "Down Agent");

            var report = discovering("", agentPorts()).runManually();

            assertThat(report).isEqualTo(new DiscoveryReport(
                    "Agent discovery is not configured: set AGENT_DISCOVERY_HOSTS and AGENT_DISCOVERY_PORTS.", 0, 0));
            assertThat(registry.contains(unreachable)).isTrue();
        }

        @Test
        void runManually_shouldRecordTheFailure_andFailWith500() {
            var failure = new IllegalStateException("registry unavailable");
            var message = "Manual agent discovery failed: registry unavailable";
            var answered = new HttpFailure(INTERNAL_SERVER_ERROR, message, failure);
            when(errors.fail(INTERNAL_SERVER_ERROR, message, null, null, failure)).thenReturn(answered);
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registryFailingWith(failure), new A2aAgentClient(), errors,
                    NO_PERIODIC_RUN);

            assertThatThrownBy(discovery::runManually).isSameAs(answered);
        }

        @Test
        void runManually_shouldRethrowAnError_afterRecordingIt() {
            var error = new OutOfMemoryError("no memory left");
            var message = "Manual agent discovery failed: no memory left";
            when(errors.fail(INTERNAL_SERVER_ERROR, message, null, null, error))
                    .thenReturn(new HttpFailure(INTERNAL_SERVER_ERROR, message, error));
            discovery = new AgentDiscovery(configOf(LOCALHOST, agentPorts()), registryFailingWith(error), new A2aAgentClient(), errors,
                    NO_PERIODIC_RUN);

            assertThatThrownBy(discovery::runManually).isSameAs(error);

            verify(errors).fail(INTERNAL_SERVER_ERROR, message, null, null, error);
        }

        @Test
        void runManually_shouldEndInACancellation_keepingTheInterrupt_withoutRecordingAnError() {
            var manualDiscovery = discovering(LOCALHOST, agentPorts());
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(manualDiscovery::runManually).isInstanceOf(CancellationException.class)
                        .hasMessage("The manual agent discovery was interrupted");
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }
            assertThat(registry.isEmpty()).isTrue();
            verifyNoInteractions(errors);
        }
    }

    private AgentDiscovery discovering(String hosts, String ports) {
        discovery = new AgentDiscovery(configOf(hosts, ports), registry, new A2aAgentClient(), errors, NO_PERIODIC_RUN);
        return discovery;
    }

    private String agentPorts() {
        var port = URI.create(agent.baseUrl()).getPort();
        return "%d-%d".formatted(port, port);
    }

    private String registerAt(String url, String name) {
        return registry.registerOrRefresh(url, cardAt(url, name));
    }

    private AgentCard cardAt(String url, String name) {
        return AgentCard.builder(agent.cardNamed(name)).supportedInterfaces(List.of(new AgentInterface(JSONRPC.asString(), url))).build();
    }

    private AgentCard cardWithEveryFieldAt(String url) {
        var skill = AgentSkill.builder().id("skill-1").name("Skill").description("Does it").tags(List.of("tag")).examples(List.of("ex"))
                .build();
        return AgentCard.builder(agent.cardNamed("Rich Agent"))
                .provider(new AgentProvider("Agent Org", "https://agent-org.example"))
                .documentationUrl("https://agent-org.example/docs")
                .iconUrl("https://agent-org.example/icon.png")
                .skills(List.of(skill))
                .supportedInterfaces(List.of(new AgentInterface(JSONRPC.asString(), url),
                        new AgentInterface(JSONRPC.asString(), "http://agent-host:9001/second")))
                .build();
    }

    private static AgentRegistry registryFailingWith(Throwable failure) {
        var failingRegistry = mock(AgentRegistry.class);
        when(failingRegistry.agentIdByUrl(anyString())).thenThrow(failure);
        return failingRegistry;
    }

    private static OrchestratorConfig configOf(String hosts, String ports) {
        return new OrchestratorConfig(environment(Map.of("AGENT_DISCOVERY_HOSTS", hosts, "AGENT_DISCOVERY_PORTS", ports)));
    }
}
