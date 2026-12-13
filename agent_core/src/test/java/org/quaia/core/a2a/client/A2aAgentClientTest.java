// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a.client;

import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.a2a.client.A2aAgentClient.A2aCallException;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream.FollowedTask;
import org.quaia.core.integration.A2aAgentDouble;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.util.Objects.requireNonNull;
import static java.util.UUID.randomUUID;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.a2aproject.sdk.spec.TransportProtocol.JSONRPC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.integration.A2aAgentDouble.artifactUpdate;
import static org.quaia.core.integration.A2aAgentDouble.completedWith;
import static org.quaia.core.integration.A2aAgentDouble.task;

class A2aAgentClientTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Map<String, String> AUTH_HEADERS = Map.of("Authorization", "Bearer agent-token");

    private final A2aAgentDouble agent = new A2aAgentDouble();
    private final A2aAgentClient client = new A2aAgentClient();

    @AfterEach
    void stopAgent() {
        agent.close();
    }

    @Nested
    class FetchCard {

        @Test
        void fetchCard_shouldReturnTheCardTheAgentServesBelowItsBaseUrl_sendingTheHeaders() throws Exception {
            var served = agent.cardNamed("API Test Execution Agent");
            agent.serveCard(served);

            var card = client.fetchCard(agent.baseUrl(), Map.of("X-API-Key", "internal-key"), TIMEOUT);

            assertThat(card.name()).isEqualTo("API Test Execution Agent");
            assertThat(card.version()).isEqualTo(served.version());
            assertThat(card.capabilities().streaming()).isTrue();
            assertThat(card.supportedInterfaces()).isEqualTo(served.supportedInterfaces());
            assertThat(agent.cardHeaderValues("X-API-Key")).containsExactly("internal-key");
        }

        @Test
        void fetchCard_shouldFail_whenTheAgentAnswersWithoutACard() {
            agent.failCardRequests(503);

            assertThatThrownBy(() -> client.fetchCard(agent.baseUrl(), Map.of(), TIMEOUT)).isInstanceOf(A2aCallException.class);
        }

        @Test
        void fetchCard_shouldFail_whenTheAgentCannotBeReached() {
            assertThatThrownBy(() -> client.fetchCard(closedPortUrl(), Map.of(), TIMEOUT)).isInstanceOf(A2aCallException.class);
        }

        @Test
        void fetchCard_shouldFail_whenTheUrlIsNoUrl() {
            assertThatThrownBy(() -> client.fetchCard("http://agent host:8001", Map.of(), TIMEOUT)).isInstanceOf(A2aCallException.class);
        }

        @Test
        @Timeout(5)
        void fetchCard_shouldGiveUpInTime_andShutItsHttpClientDown_whenTheCardArrivesTooLate() {
            agent.serveCard(agent.cardNamed("Slow Agent"), Duration.ofSeconds(4));
            var usedHttpClients = new CopyOnWriteArrayList<HttpClient>();

            assertThatThrownBy(() -> recording(usedHttpClients).fetchCard(agent.baseUrl(), Map.of(), Duration.ofMillis(200)))
                    .isInstanceOf(TimeoutException.class)
                    .hasMessage("timed out");
            assertThat(usedHttpClients).singleElement().satisfies(httpClient ->
                    assertThat(httpClient.awaitTermination(Duration.ofSeconds(2))).isTrue());
        }

        @Test
        void fetchCard_shouldPassAnErrorOfTheCallOnUnchanged() {
            assertThatThrownBy(() -> client.fetchCard(agent.baseUrl(), unreadableHeaders(), TIMEOUT))
                    .isInstanceOf(OutOfMemoryError.class)
                    .hasMessage("no memory left");
        }
    }

    @Nested
    class IsReachable {

        @Test
        void isReachable_shouldBeTrue_whenTheAgentAnswersItsCardWith200() throws Exception {
            assertThat(client.isReachable(agent.baseUrl(), TIMEOUT)).isTrue();
        }

        @ParameterizedTest
        @ValueSource(ints = {201, 302, 401, 403, 404, 500, 503})
        void isReachable_shouldBeFalse_whenTheAgentAnswersAnyOtherStatus(int status) throws Exception {
            agent.failCardRequests(status);

            assertThat(client.isReachable(agent.baseUrl(), TIMEOUT)).isFalse();
        }

        @Test
        void isReachable_shouldBeFalse_whenTheAgentCannotBeReached() throws Exception {
            assertThat(client.isReachable(closedPortUrl(), TIMEOUT)).isFalse();
        }

        @Test
        @Timeout(5)
        void isReachable_shouldBeFalse_whenTheCardArrivesTooLate() throws Exception {
            agent.serveCard(agent.cardNamed("Slow Agent"), Duration.ofSeconds(4));

            assertThat(client.isReachable(agent.baseUrl(), Duration.ofMillis(200))).isFalse();
        }
    }

    @Nested
    class Send {
        @Test
        void send_shouldHandOverEveryEventInTheOrderItArrives_untilTheStreamEnds() throws Exception {
            agent.answerWith(completedWith(artifactUpdate("result", Map.of("status", "done"))));

            var events = new ArrayList<ClientEvent>();
            try (var stream = client.send(streamingCard(), message(), AUTH_HEADERS)) {
                for (var event = stream.next(TIMEOUT); event.isPresent(); event = stream.next(TIMEOUT)) {
                    events.add(event.get());
                }
                assertThat(stream.next(TIMEOUT)).isEmpty();
            }

            assertThat(events).hasSize(3);
            assertThat(statusOf(events.get(0))).isEqualTo(TASK_STATE_WORKING);
            assertThat(updateOf(events.get(1))).isInstanceOfSatisfying(TaskArtifactUpdateEvent.class,
                    update -> assertThat(update.artifact().name()).isEqualTo("result"));
            assertThat(statusOf(events.get(2))).isEqualTo(TASK_STATE_COMPLETED);
            assertThat(agent.headerValues("Authorization")).as("the card request, then the message")
                    .containsExactly("", "Bearer agent-token");
        }

        @Test
        void follow_shouldEndAtTheTerminalStatus_withEveryArtifactAndTheTaskId_handingEveryEventToTheListenerFirst() throws Exception {
            agent.answerWith(completedWith(artifactUpdate("result", Map.of("status", "done"))));

            var events = new ArrayList<ClientEvent>();
            try (var stream = client.send(streamingCard(), message(), Map.of())) {
                var task = stream.follow(TIMEOUT, InstantSource.system(), events::add);

                assertThat(task.end()).isEqualTo(FollowedTask.End.TERMINAL_STATUS);
                assertThat(requireNonNull(task.status()).state()).isEqualTo(TASK_STATE_COMPLETED);
                assertThat(task.taskId()).isNotBlank();
                assertThat(task.artifacts()).extracting(Artifact::name).containsExactly("result");
            }
            assertThat(events).hasSize(3);
        }

        @Test
        void follow_shouldEndWithTheStream_andKeepTheWholeTask_whenTheAgentDoesNotStream() throws Exception {
            agent.answerWithoutStreaming(task(TASK_STATE_COMPLETED, "result", Map.of("status", "done")));

            try (var stream = client.send(client.fetchCard(agent.interfaceUrl(), Map.of(), TIMEOUT), message(), Map.of())) {
                var task = stream.follow(TIMEOUT, InstantSource.system(), _ -> {
                });

                assertThat(task.end()).isEqualTo(FollowedTask.End.STREAM_CLOSED);
                assertThat(requireNonNull(task.status()).state()).isEqualTo(TASK_STATE_COMPLETED);
                assertThat(task.artifacts()).extracting(Artifact::name).containsExactly("result");
            }
        }

        @Test
        void follow_shouldEndWithoutAStatus_whenTheDeadlineHasPassedBeforeTheFirstEvent() throws Exception {
            agent.answerWith(completedWith(artifactUpdate("result", Map.of("status", "done"))));
            var start = Instant.parse("2026-11-19T10:00:00Z");
            var readings = new AtomicInteger();
            InstantSource clock = () -> readings.getAndIncrement() == 0 ? start : start.plus(TIMEOUT).plusSeconds(1);

            try (var stream = client.send(streamingCard(), message(), Map.of())) {
                var task = stream.follow(TIMEOUT, clock, _ -> {
                });

                assertThat(task.end()).isEqualTo(FollowedTask.End.DEADLINE_PASSED);
                assertThat(task.status()).isNull();
                assertThat(task.artifacts()).isEmpty();
            }
        }

        @Test
        void send_shouldHandOverTheWholeTask_whenTheAgentDoesNotStream() throws Exception {
            agent.answerWithoutStreaming(task(TASK_STATE_COMPLETED, "result", Map.of("status", "done")));

            try (var stream = client.send(client.fetchCard(agent.interfaceUrl(), Map.of(), TIMEOUT), message(), Map.of())) {
                assertThat(stream.next(TIMEOUT)).get().isInstanceOfSatisfying(TaskEvent.class,
                        event -> assertThat(event.getTask().status().state()).isEqualTo(TASK_STATE_COMPLETED));
                assertThat(stream.next(TIMEOUT)).isEmpty();
            }
        }

        @Test
        void send_shouldHandOverAnArtifactOfSeveralMebibytes_asTheUiAgentStreamsAScreenshot() throws Exception {
            var screenshot = "A".repeat(3 * 1024 * 1024);
            agent.answerWith(completedWith(artifactUpdate("screenshot", Map.of("image", screenshot))));

            try (var stream = client.send(streamingCard(), message(), Map.of())) {
                assertThat(statusOf(stream.next(TIMEOUT).orElseThrow())).isEqualTo(TASK_STATE_WORKING);
                assertThat(updateOf(stream.next(TIMEOUT).orElseThrow())).isInstanceOfSatisfying(TaskArtifactUpdateEvent.class,
                        update -> assertThat(update.artifact().parts()).singleElement().isInstanceOfSatisfying(DataPart.class,
                                part -> assertThat(part.data()).isEqualTo(Map.of("image", screenshot))));
            }
        }

        @Test
        void next_shouldFail_whenAnEventExceedsTheLimit() throws Exception {
            agent.answerWith(completedWith(artifactUpdate("screenshot", Map.of("image", "A".repeat(2048)))));
            var limitedClient = new A2aAgentClient(_ -> HttpClient.newBuilder().version(HTTP_1_1).build(), 1024);

            try (var stream = limitedClient.send(streamingCard(), message(), Map.of())) {
                assertThat(statusOf(stream.next(TIMEOUT).orElseThrow())).isEqualTo(TASK_STATE_WORKING);
                assertThatThrownBy(() -> stream.next(TIMEOUT)).isInstanceOf(A2aCallException.class)
                        .hasRootCauseMessage("Line exceeds maximum length of 1024 characters");
            }
        }

        @Test
        void maxEventChars_shouldFitAnUnscaled4kScreenshotInBase64() {
            var uncompressed4kScreenshotInBase64 = 3840 * 2160 * 3 * 4 / 3;

            assertThat(A2aAgentClient.MAX_EVENT_CHARS).isEqualTo(64 * 1024 * 1024).isGreaterThan(uncompressed4kScreenshotInBase64);
        }

        @Test
        void next_shouldEndWithoutAnEvent_whenTheAgentAnswersAServerErrorWithoutABody() throws Exception {
            agent.failMessages(500);

            try (var stream = client.send(streamingCard(), message(), Map.of())) {
                assertThat(stream.next(TIMEOUT)).isEmpty();
            }
        }

        @Test
        void next_shouldFail_whenTheStreamBreaks() throws Exception {
            agent.breakMessageStreams();

            try (var stream = client.send(streamingCard(), message(), Map.of())) {
                assertThatThrownBy(() -> stream.next(TIMEOUT)).isInstanceOf(A2aCallException.class);
                assertThat(stream.next(TIMEOUT)).isEmpty();
            }
        }

        @Test
        @Timeout(5)
        void next_shouldTimeOut_whenNoEventArrivesInTime() {
            agent.answerWith(completedWith(), Duration.ofSeconds(4));

            try (var stream = client.send(streamingCard(), message(), Map.of())) {
                assertThatThrownBy(() -> stream.next(Duration.ofMillis(200))).isInstanceOf(TimeoutException.class).hasMessage("timed out");
            }
        }

        @Test
        void next_shouldPassAnErrorOfTheCallOnUnchanged() {
            try (var stream = client.send(streamingCard(), message(), unreadableHeaders())) {
                assertThatThrownBy(() -> stream.next(TIMEOUT)).isInstanceOf(OutOfMemoryError.class).hasMessage("no memory left");
            }
        }

        @Test
        @Timeout(5)
        void close_shouldStopTheCall_andShutItsHttpClientDown_whenTheReaderIsInterrupted() throws Exception {
            agent.answerWith(completedWith(), Duration.ofSeconds(4));
            var card = streamingCard();
            var usedHttpClients = new CopyOnWriteArrayList<HttpClient>();
            var thrown = new AtomicReference<Throwable>();

            var reader = Thread.ofVirtual().start(() -> {
                try (var stream = recording(usedHttpClients).send(card, message(), Map.of())) {
                    stream.next(TIMEOUT);
                } catch (InterruptedException | TimeoutException e) {
                    thrown.set(e);
                }
            });
            reader.interrupt();

            assertThat(reader.join(Duration.ofSeconds(3))).isTrue();
            assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
            assertThat(usedHttpClients).singleElement().satisfies(httpClient ->
                    assertThat(httpClient.awaitTermination(Duration.ofSeconds(2))).isTrue());
        }

        private AgentCard streamingCard() {
            try {
                return client.fetchCard(agent.interfaceUrl(), Map.of(), TIMEOUT);
            } catch (TimeoutException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Nested
    class Cancel {

        @Test
        void cancel_shouldBeTrue_andLogTheCancel_whenTheAgentAnswersThatTheTaskIsCancelled() throws Exception {
            var cancelled = new AtomicBoolean();

            var messages = loggedMessagesOf(A2aAgentClient.class, () -> cancelled.set(cancelQuietly("task-1")));

            assertThat(cancelled).isTrue();
            assertThat(agent.cancelledTaskIds()).containsExactly("task-1");
            assertThat(agent.cancelHeaderValues("Authorization")).containsExactly("Bearer agent-token");
            assertThat(messages).containsExactly("Task task-1 cancellation request sent successfully.");
        }

        @Test
        void cancel_shouldBeFalse_andWarn_whenTheAgentAnswersAnotherState() {
            agent.answerCancelsWith(TASK_STATE_WORKING);
            var cancelled = new AtomicBoolean(true);

            var messages = loggedMessagesOf(A2aAgentClient.class, () -> cancelled.set(cancelQuietly("task-1")));

            assertThat(cancelled).isFalse();
            assertThat(messages).containsExactly("Task cancellation failed: got status TASK_STATE_WORKING and message ");
        }

        @ParameterizedTest
        @ValueSource(ints = {404, 500})
        void cancel_shouldBeFalse_andWarn_whenTheCancelFails(int status) {
            agent.failCancels(status);
            var cancelled = new AtomicBoolean(true);

            var messages = loggedMessagesOf(A2aAgentClient.class, () -> cancelled.set(cancelQuietly("task-1")));

            assertThat(cancelled).isFalse();
            assertThat(messages).singleElement().asString().startsWith("Failed to cancel task task-1: ");
        }

        @Test
        @Timeout(5)
        void cancel_shouldBeFalse_andWarn_whenTheAgentDoesNotAnswerInTime() {
            agent.answerCancelsWith(TASK_STATE_CANCELED, Duration.ofSeconds(4));
            var card = agent.cardNamed("Slow Agent");
            var cancelled = new AtomicBoolean(true);

            var messages = loggedMessagesOf(A2aAgentClient.class, () -> {
                try {
                    cancelled.set(client.cancel(card, "task-1", Map.of(), Duration.ofMillis(200)));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });

            assertThat(cancelled).isFalse();
            assertThat(messages).containsExactly("Failed to cancel task task-1: timed out");
        }

        @Test
        void cancel_shouldBeFalse_whenTheCardHasNoInterface() throws Exception {
            var card = AgentCard.builder(agent.cardNamed("Interfaceless Agent")).supportedInterfaces(List.of()).build();

            assertThat(client.cancel(card, "task-1", Map.of(), TIMEOUT)).isFalse();
        }

        private boolean cancelQuietly(String taskId) {
            try {
                return client.cancel(agent.cardNamed("Stuck Agent"), taskId, AUTH_HEADERS, TIMEOUT);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    void everyCall_shouldReachAnAgentOnAHyphenatedHost_asTheStackNamesItsServices() throws Exception {
        var agentUrl = "http://agent-host:8001";
        agent.serveCard(AgentCard.builder(agent.cardNamed("Hyphenated Agent"))
                .supportedInterfaces(List.of(new AgentInterface(JSONRPC.asString(), agentUrl))).build());
        var proxy = ProxySelector.of(new InetSocketAddress("localhost", URI.create(agent.baseUrl()).getPort()));
        var proxiedClient = new A2aAgentClient(_ -> HttpClient.newBuilder().version(HTTP_1_1).proxy(proxy).build());

        var card = proxiedClient.fetchCard(agentUrl, Map.of(), TIMEOUT);
        var reachable = proxiedClient.isReachable(agentUrl, TIMEOUT);
        var cancelled = proxiedClient.cancel(card, "task-1", AUTH_HEADERS, TIMEOUT);
        var events = new ArrayList<ClientEvent>();
        try (var stream = proxiedClient.send(card, message(), Map.of())) {
            for (var event = stream.next(TIMEOUT); event.isPresent(); event = stream.next(TIMEOUT)) {
                events.add(event.get());
            }
        }

        assertThat(card.name()).isEqualTo("Hyphenated Agent");
        assertThat(reachable).isTrue();
        assertThat(cancelled).isTrue();
        assertThat(events).hasSize(2);
        assertThat(agent.headerValues("Host")).hasSize(4).containsOnly("agent-host:8001");
    }

    // Read only on the thread that makes the call, so the error arises inside the call as one of the HTTP layer would.
    private static Map<String, String> unreadableHeaders() {
        return new AbstractMap<>() {
            @Override
            public Set<Entry<String, String>> entrySet() {
                throw new OutOfMemoryError("no memory left");
            }
        };
    }

    private static A2aAgentClient recording(List<HttpClient> usedHttpClients) {
        return new A2aAgentClient(_ -> {
            var httpClient = HttpClient.newBuilder().version(HTTP_1_1).build();
            usedHttpClients.add(httpClient);
            return httpClient;
        });
    }

    private static Message message() {
        return Message.builder().role(Message.Role.ROLE_USER).messageId(randomUUID().toString()).parts(new TextPart("Run TC-1")).build();
    }

    private static TaskState statusOf(ClientEvent event) {
        return ((TaskStatusUpdateEvent) updateOf(event)).status().state();
    }

    private static Object updateOf(ClientEvent event) {
        return ((TaskUpdateEvent) event).getUpdateEvent();
    }

    private static String closedPortUrl() {
        try (var socket = new ServerSocket(0)) {
            return "http://localhost:%d".formatted(socket.getLocalPort());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
