// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentActivityEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentSnapshot;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AuthErrorEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.GapEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.LogBatchEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.RunningTaskSnapshot;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.SnapshotEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.TaskDoneEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.Subscriber;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class StreamingHubTest {
    private static final Duration NO_WAIT = Duration.ZERO;
    private static final Duration WAIT = Duration.ofSeconds(5);

    private final StreamingHub hub = new StreamingHub();

    @Test
    void delivery_shouldHandAGlobalEventToEveryGlobalSubscriber() throws Exception {
        try (var first = hub.subscribeGlobal(); var second = hub.subscribeGlobal()) {
            var event = done("t1");

            hub.publishGlobal(event);

            assertThat(first.poll(NO_WAIT)).contains(event);
            assertThat(second.poll(NO_WAIT)).contains(event);
        }
    }

    @Test
    void delivery_shouldHandAnAgentsEventOnlyToThatAgentsSubscribers() throws Exception {
        try (var agentA = hub.subscribeAgent("agent-a"); var agentB = hub.subscribeAgent("agent-b"); var global = hub.subscribeGlobal()) {
            var event = new LogBatchEvent("t1", List.of());

            hub.publishAgent("agent-a", event);

            assertThat(agentA.poll(NO_WAIT)).contains(event);
            assertThat(agentB.poll(NO_WAIT)).isEmpty();
            assertThat(global.poll(NO_WAIT)).isEmpty();
        }
    }

    @Test
    @Timeout(10)
    void delivery_shouldWakeASubscriberThatWaitsForAnEvent() throws Exception {
        try (var subscriber = hub.subscribeGlobal(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var poller = new AtomicReference<Thread>();
            var polled = executor.submit(() -> {
                poller.set(Thread.currentThread());
                return subscriber.poll(WAIT);
            });
            awaitWaiting(poller);

            hub.publishGlobal(done("t1"));

            assertThat(polled.get(5, TimeUnit.SECONDS)).contains(done("t1"));
        }
    }

    @Test
    @Timeout(5)
    void poll_shouldGiveNothing_whenNoEventArrivesWithinTheTimeout() throws Exception {
        try (var subscriber = hub.subscribeGlobal()) {
            assertThat(subscriber.poll(Duration.ofMillis(50))).isEmpty();
        }
    }

    @Test
    @Timeout(10)
    void poll_shouldThrow_whenTheWaitingThreadIsInterrupted() throws Exception {
        try (var subscriber = hub.subscribeGlobal(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var poller = new AtomicReference<Thread>();
            var polled = executor.submit(() -> {
                poller.set(Thread.currentThread());
                try {
                    subscriber.poll(WAIT);
                    return "returned";
                } catch (InterruptedException _) {
                    return "interrupted";
                }
            });
            awaitWaiting(poller);

            poller.get().interrupt();

            assertThat(polled.get(5, TimeUnit.SECONDS)).isEqualTo("interrupted");
        }
    }

    @Test
    void cleanup_shouldRemoveTheAgentsEntry_whenItsLastSubscriberCloses() throws Exception {
        var first = hub.subscribeAgent("agent-a");
        var second = hub.subscribeAgent("agent-a");

        first.close();
        var isKeptForTheSecond = hub.hasSubscribersOf("agent-a");
        second.close();

        assertThat(isKeptForTheSecond).isTrue();
        assertThat(hub.hasSubscribersOf("agent-a")).isFalse();
    }

    @Test
    void close_shouldEndTheDeliveryToTheSubscriber() throws Exception {
        var subscriber = hub.subscribeGlobal();
        subscriber.close();

        hub.publishGlobal(done("t1"));

        assertThat(subscriber.poll(NO_WAIT)).isEmpty();
    }

    @Test
    void coalescing_shouldReplaceTheWaitingActivityOfTheSameTask_inItsPlace() throws Exception {
        try (var subscriber = hub.subscribeGlobal()) {
            hub.publishGlobal(new AgentActivityEvent("t1", "agent-1", "old"));
            hub.publishGlobal(done("t0"));
            hub.publishGlobal(new AgentActivityEvent("t1", "agent-1", "new"));

            assertThat(drain(subscriber)).containsExactly(new AgentActivityEvent("t1", "agent-1", "new"), done("t0"));
        }
    }

    @Test
    void coalescing_shouldKeepTheActivitiesOfDifferentTasks() throws Exception {
        try (var subscriber = hub.subscribeGlobal()) {
            hub.publishGlobal(new AgentActivityEvent("t1", "agent-1", "a"));
            hub.publishGlobal(new AgentActivityEvent("t2", "agent-1", "b"));
            hub.publishGlobal(new AgentActivityEvent("", "agent-1", "no task"));
            hub.publishGlobal(new AgentActivityEvent("", "agent-1", "no task either"));

            assertThat(drain(subscriber)).extracting(event -> ((AgentActivityEvent) event).text())
                    .containsExactly("a", "b", "no task", "no task either");
        }
    }

    @Test
    void coalescing_shouldAppendANewActivity_onceTheEarlierOneWasDelivered() throws Exception {
        try (var subscriber = hub.subscribeGlobal()) {
            hub.publishGlobal(new AgentActivityEvent("t1", "agent-1", "first"));
            var delivered = subscriber.poll(NO_WAIT);

            hub.publishGlobal(new AgentActivityEvent("t1", "agent-1", "second"));

            assertThat(delivered).contains(new AgentActivityEvent("t1", "agent-1", "first"));
            assertThat(drain(subscriber)).containsExactly(new AgentActivityEvent("t1", "agent-1", "second"));
        }
    }

    @Test
    void overflowGap_shouldDropTheOldestAndTheNewEvent_andMarkEachLossByTheNewEventsNumber() throws Exception {
        try (var subscriber = hub.subscribeGlobal()) {
            for (int number = 0; number < Subscriber.CAPACITY + 5; number++) {
                hub.publishGlobal(done("t%d".formatted(number)));
            }

            var events = drain(subscriber);

            assertThat(events).hasSize(Subscriber.CAPACITY);
            assertThat(events.getFirst()).isEqualTo(done("t5"));
            assertThat(events.get(Subscriber.CAPACITY - 6)).isEqualTo(done("t255"));
            assertThat(events.subList(Subscriber.CAPACITY - 5, Subscriber.CAPACITY)).containsExactlyElementsOf(
                    LongStream.rangeClosed(256, 260).mapToObj(number -> new GapEvent("queueOverflow", number, number)).toList());
        }
    }

    @Test
    void overflowGap_shouldForgetADroppedActivity_soThatTheNextActivityOfItsTaskIsDelivered() throws Exception {
        try (var subscriber = hub.subscribeGlobal()) {
            hub.publishGlobal(new AgentActivityEvent("t1", "agent-1", "dropped"));
            for (int number = 1; number <= Subscriber.CAPACITY; number++) {
                hub.publishGlobal(done("t%d".formatted(number)));
            }
            drain(subscriber);

            hub.publishGlobal(new AgentActivityEvent("t1", "agent-1", "next"));

            assertThat(drain(subscriber)).containsExactly(new AgentActivityEvent("t1", "agent-1", "next"));
        }
    }

    @Test
    void shutdownDrains_everyWaitingEventOfEverySubscriber() throws Exception {
        try (var global = hub.subscribeGlobal(); var agent = hub.subscribeAgent("agent-1")) {
            hub.publishGlobal(done("t1"));
            hub.publishAgent("agent-1", new LogBatchEvent("t1", List.of()));

            hub.shutdown();

            assertThat(global.poll(NO_WAIT)).isEmpty();
            assertThat(agent.poll(NO_WAIT)).isEmpty();
        }
    }

    private static TaskDoneEvent done(String taskId) {
        return new TaskDoneEvent(taskId, "agent-1", TaskStatus.COMPLETED, null);
    }

    // Waits until the polling thread is parked in its timed wait, so that the event or the interrupt reaches a waiting poll.
    private static void awaitWaiting(AtomicReference<Thread> poller) {
        while (poller.get() == null || poller.get().getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
    }

    private static List<DashboardEvent> drain(Subscriber subscriber) throws InterruptedException {
        var events = new ArrayList<DashboardEvent>();
        for (var event = subscriber.poll(NO_WAIT); event.isPresent(); event = subscriber.poll(NO_WAIT)) {
            events.add(event.get());
        }
        return events;
    }

    @Nested
    class DashboardEventTests {
        private static final ObjectMapper JSON = new ObjectMapper();

        @ParameterizedTest(name = "{1}")
        @MethodSource("events")
        void json_shouldCarryTheVersionTheTypeAndTheCamelCaseFieldsOfTheEvent(DashboardEvent event, String type, String expectedJson)
                throws Exception {
            assertThat(JSON.readTree(JsonMappers.toJson(event))).isEqualTo(JSON.readTree(expectedJson));
            assertThat(event.type()).isEqualTo(type);
        }

        @Test
        void json_shouldStartWithTheVersionAndTheType() {
            assertThat(JsonMappers.toJson(new GapEvent("queueOverflow", 3, 3))).startsWith("{\"version\":1,\"type\":\"gap\",");
        }

        static Stream<Arguments> events() {
            var entry = new LogEntry("t1:1", "2026-01-01T12:00:00", "INFO", "agent", "one", "t1", "agent-1", null);
            return Stream.of(
                    arguments(new AgentActivityEvent("t1", "agent-1", "Reading the story"), "agentActivity", """
                            {"version": 1, "type": "agentActivity", "taskId": "t1", "agentId": "agent-1",
                             "text": "Reading the story"}"""),
                    arguments(new LogBatchEvent("t1", List.of(entry)), "logBatch", """
                            {"version": 1, "type": "logBatch", "taskId": "t1",
                             "entries": [{"id": "t1:1", "timestamp": "2026-01-01T12:00:00", "level": "INFO", "logger": "agent",
                                          "message": "one", "taskId": "t1", "agentId": "agent-1", "agentName": null}]}"""),
                    arguments(new TaskDoneEvent("t1", "agent-1", TaskStatus.FAILED, null), "taskDone", """
                            {"version": 1, "type": "taskDone", "taskId": "t1", "agentId": "agent-1", "status": "FAILED",
                             "errorMessage": null}"""),
                    arguments(new GapEvent("queueOverflow", 256, 256), "gap", """
                            {"version": 1, "type": "gap", "reason": "queueOverflow", "since": 256, "until": 256}"""),
                    arguments(new SnapshotEvent(List.of(new AgentSnapshot("agent-1", "Agent 1", AgentStatus.BUSY, List.of("t1"))),
                            List.of(new RunningTaskSnapshot("t1", "agent-1", "Review KAN-1", null))), "snapshot", """
                            {"version": 1,
                             "agents": [{"id": "agent-1", "name": "Agent 1", "status": "BUSY", "runningTaskIds": ["t1"]}],
                             "runningTasks": [{"taskId": "t1", "agentId": "agent-1", "description": "Review KAN-1",
                                                "currentActivity": null}]}"""),
                    arguments(new AuthErrorEvent(), "authError", """
                            {"version": 1, "type": "authError"}"""));
        }
    }
}
