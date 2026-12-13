// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.Context;
import io.javalin.http.sse.SseClient;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentInterface;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentActivityEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentSnapshot;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.RunningTaskSnapshot;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskRecord;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static io.javalin.http.HttpStatus.UNPROCESSABLE_CONTENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.a2a.AgentCardProducer.TASK_CAPACITY_EXTENSION_URI;
import static org.quaia.core.utils.JsonMappers.toJson;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;

class DashboardStreamsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-17T09:00:00.500Z");
    private static final Duration SHORT_HEARTBEAT = Duration.ofMillis(10);

    private final AgentRegistry registry = new AgentRegistry();
    private final TaskHistory tasks = new TaskHistory(mock(DashboardStateStore.class));
    private final StreamingHub hub = new StreamingHub();
    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
    private final SseClient client = mock(SseClient.class);
    private DashboardStreams streams = streams(SHORT_HEARTBEAT);

    @AfterEach
    void closeStreams() {
        streams.close();
    }

    private DashboardStreams streams(Duration heartbeat) {
        return new DashboardStreams(registry, tasks, hub, now::get, heartbeat);
    }

    private static Context contextWith(@Nullable String streamToken) {
        var context = mock(Context.class);
        when(context.queryParam("streamToken")).thenReturn(streamToken);
        return context;
    }

    @Test
    void mint_shouldIssueAUrlSafe256BitToken_validForFiveMinutes() {
        var token = streams.mint();

        assertThat(token.streamToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(token.expiresAt()).isEqualTo("2026-11-17T09:05:00.500000+00:00");
        assertThat(streams.tokenExpiryOf(contextWith(token.streamToken()))).isEqualTo(Instant.parse("2026-11-17T09:05:00.500Z"));
        assertThat(streams.mint().streamToken()).isNotEqualTo(token.streamToken());
        assertThat(token.toString()).doesNotContain(token.streamToken());
    }

    @Test
    void tokenExpiryOf_shouldRefuseWith422_whenTheRequestNamesNoToken() {
        assertThatThrownBy(() -> streams.tokenExpiryOf(contextWith(null))).isInstanceOfSatisfying(HttpFailure.class, failure -> {
            assertThat(failure.status()).isEqualTo(UNPROCESSABLE_CONTENT);
            assertThat(failure).hasMessage("streamToken is required");
        });
    }

    @Test
    void tokenExpiryOf_shouldRefuseWith401_anUnknownOrEmptyToken() {
        for (var token : List.of("bogus-token", "")) {
            assertThatThrownBy(() -> streams.tokenExpiryOf(contextWith(token))).isInstanceOfSatisfying(HttpFailure.class,
                    failure -> {
                        assertThat(failure.status()).isEqualTo(UNAUTHORIZED);
                        assertThat(failure).hasMessage("Invalid or expired stream token");
                    });
        }
    }

    @Test
    void tokenExpiryOf_shouldRefuseWith401_aTokenFromItsExpiryOn() {
        var token = streams.mint().streamToken();
        now.set(NOW.plus(Duration.ofMinutes(5)).minusNanos(1000));
        assertThat(streams.tokenExpiryOf(contextWith(token))).isNotNull();
        now.set(NOW.plus(Duration.ofMinutes(5)));

        assertThatThrownBy(() -> streams.tokenExpiryOf(contextWith(token))).isInstanceOf(HttpFailure.class);
    }

    @Test
    void mint_shouldDropTheExpiredTokens_soThatTheyStayRefused() {
        var expired = streams.mint().streamToken();
        now.set(NOW.plus(Duration.ofMinutes(5)));
        var fresh = streams.mint().streamToken();
        now.set(NOW);

        assertThatThrownBy(() -> streams.tokenExpiryOf(contextWith(expired))).isInstanceOf(HttpFailure.class);
        assertThat(streams.tokenExpiryOf(contextWith(fresh))).isEqualTo(Instant.parse("2026-11-17T09:10:00.500Z"));
    }

    @Test
    void snapshot_shouldBeEmpty_withoutAgentsOrTasks_andCarryTheFormatVersion() throws Exception {
        var snapshot = streams.snapshot();

        assertThat(JSON.readTree(toJson(snapshot)))
                .isEqualTo(JSON.readTree("{\"version\": 1, \"agents\": [], \"runningTasks\": []}"));
    }

    @Test
    void snapshot_shouldListEveryAgentWithItsRunningTasks_andEveryRunningTaskWithItsActivity() {
        var first = registry.registerOrRefresh("http://a:1", card("Release Notes Agent", 4));
        var second = registry.registerOrRefresh("http://b:1", card("UI Agent", 1));
        registry.reserveTask(first, "t1");
        registry.reserveTask(first, "t2");
        registry.updateStatus(second, BUSY);
        tasks.add(TaskRecord.started("t1", first, "Release Notes Agent", "summarize notes", TaskStatus.RUNNING, NOW));
        tasks.add(TaskRecord.started("t2", first, "Release Notes Agent", "done already", TaskStatus.COMPLETED, NOW));
        tasks.setCurrentActivity("t1", "reading the graph");

        var snapshot = streams.snapshot();

        assertThat(snapshot.agents()).containsExactly(new AgentSnapshot(first, "Release Notes Agent", AVAILABLE, List.of("t1", "t2")),
                new AgentSnapshot(second, "UI Agent", BUSY, List.of()));
        assertThat(snapshot.runningTasks()).containsExactly(new RunningTaskSnapshot("t1", first, "summarize notes", "reading the graph"));
    }

    @Test
    void forward_shouldSendEachEventUnderItsType_withItsJson() throws Exception {
        when(client.terminated()).thenReturn(false, true);
        try (var subscriber = hub.subscribeGlobal()) {
            hub.publishGlobal(new AgentActivityEvent("t1", "a1", "working"));

            streams.forward(subscriber, client, NOW.plusSeconds(60));
        }

        verify(client).sendEvent("agentActivity", """
                {"version":1,"type":"agentActivity","taskId":"t1","agentId":"a1","text":"working"}""");
    }

    @Test
    void forward_shouldSendAHeartbeat_afterAnIntervalWithoutEvents() throws Exception {
        when(client.terminated()).thenReturn(false, true);
        try (var subscriber = hub.subscribeGlobal()) {
            streams.forward(subscriber, client, NOW.plusSeconds(60));
        }

        verify(client).sendEvent("heartbeat", "{}");
    }

    @Test
    void forward_shouldEndWithAnAuthError_onceTheTokenExpired_evenWithEventsWaiting() throws Exception {
        when(client.terminated()).thenReturn(false);
        try (var subscriber = hub.subscribeGlobal()) {
            hub.publishGlobal(new AgentActivityEvent("t1", "a1", "working"));

            streams.forward(subscriber, client, NOW);
        }

        verify(client).sendEvent("authError", "{\"version\":1,\"type\":\"authError\"}");
        verify(client, never()).sendEvent(eq("agentActivity"), anyString());
    }

    @Test
    void forward_shouldCheckTheExpiryBeforeEveryEvent_ofAContinuouslyActiveStream() throws Exception {
        when(client.terminated()).thenReturn(false);
        doAnswer(_ -> {
            now.set(NOW.plusSeconds(1));
            return null;
        }).when(client).sendEvent(eq("agentActivity"), anyString());
        try (var subscriber = hub.subscribeGlobal()) {
            hub.publishGlobal(new AgentActivityEvent("t1", "a1", "first"));
            hub.publishGlobal(new AgentActivityEvent("t2", "a1", "second"));

            streams.forward(subscriber, client, NOW.plusSeconds(1));
        }

        var order = inOrder(client);
        order.verify(client).sendEvent(eq("agentActivity"), contains("first"));
        order.verify(client).sendEvent("authError", "{\"version\":1,\"type\":\"authError\"}");
        verify(client, never()).sendEvent(eq("agentActivity"), contains("second"));
    }

    @Test
    void streamGlobal_shouldSendTheSnapshotFirst_andCloseTheClientWhenItGoesAway() {
        when(client.terminated()).thenReturn(true);

        streams.streamGlobal(client, NOW.plusSeconds(60));

        var order = inOrder(client);
        order.verify(client).keepAlive();
        order.verify(client, timeout(2000)).sendEvent("snapshot", "{\"version\":1,\"agents\":[],\"runningTasks\":[]}");
        order.verify(client, timeout(2000)).close();
    }

    @Test
    void streamAgent_shouldStartWithAHeartbeat_beforeAnyEvent() {
        when(client.terminated()).thenReturn(true);

        streams.streamAgent(client, "agent-1", NOW.plusSeconds(60));

        var order = inOrder(client);
        order.verify(client).keepAlive();
        order.verify(client, timeout(2000)).sendEvent("heartbeat", "{}");
        order.verify(client, timeout(2000)).close();
    }

    @Test
    void streamAgent_shouldForwardOnlyTheAgentsEvents() {
        when(client.terminated()).thenReturn(false);

        streams.streamAgent(client, "agent-1", NOW.plusSeconds(60));
        verify(client, timeout(2000).atLeastOnce()).sendEvent("heartbeat", "{}");
        hub.publishAgent("agent-2", new AgentActivityEvent("t2", "agent-2", "other"));
        hub.publishAgent("agent-1", new AgentActivityEvent("t1", "agent-1", "mine"));

        verify(client, timeout(2000)).sendEvent("agentActivity",
                "{\"version\":1,\"type\":\"agentActivity\",\"taskId\":\"t1\",\"agentId\":\"agent-1\",\"text\":\"mine\"}");
        verify(client, never()).sendEvent("agentActivity",
                "{\"version\":1,\"type\":\"agentActivity\",\"taskId\":\"t2\",\"agentId\":\"agent-2\",\"text\":\"other\"}");
    }

    @Test
    void stream_shouldLogAFailure_andCloseTheClient() {
        when(client.terminated()).thenReturn(false);
        doThrow(new IllegalStateException("broken pipe")).when(client).sendEvent("heartbeat", "{}");

        var messages = loggedMessagesOf(DashboardStreams.class, () -> {
            streams.streamAgent(client, "agent-1", NOW.plusSeconds(60));
            verify(client, timeout(2000)).close();
        });

        assertThat(messages).containsExactly("A dashboard stream ended with a failure");
    }

    @Test
    void stream_shouldLogAnError_andCloseTheClient() {
        when(client.terminated()).thenReturn(false);
        doThrow(new OutOfMemoryError("no memory left")).when(client).sendEvent("heartbeat", "{}");

        var messages = loggedMessagesOf(DashboardStreams.class, () -> {
            streams.streamAgent(client, "agent-1", NOW.plusSeconds(60));
            verify(client, timeout(2000)).close();
        });

        assertThat(messages).containsExactly("A dashboard stream ended with a failure");
    }

    @Test
    void defaults_shouldBeTheHeartbeatIntervalAndTheStreamTokenLifetimeOfTheDeployedService() {
        assertThat(DashboardStreams.HEARTBEAT_INTERVAL).isEqualTo(Duration.ofSeconds(15));
        assertThat(DashboardStreams.STREAM_TOKEN_LIFETIME).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void close_shouldEndEveryOpenStream_andCloseItsClient() {
        streams.close();
        streams = streams(Duration.ofMinutes(1));
        when(client.terminated()).thenReturn(false);
        streams.streamAgent(client, "agent-1", NOW.plusSeconds(600));
        verify(client, timeout(2000)).sendEvent("heartbeat", "{}");

        streams.close();

        verify(client, timeout(2000)).close();
        assertThat(hub.hasSubscribersOf("agent-1")).isFalse();
    }

    private static AgentCard card(String name, int capacity) {
        return AgentCard.builder()
                .name(name)
                .description("A test agent")
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder().streaming(true)
                        .extensions(List.of(new AgentExtension(null, Map.of("capacity", capacity), false, TASK_CAPACITY_EXTENSION_URI)))
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://agent-host:8001")))
                .build();
    }
}
