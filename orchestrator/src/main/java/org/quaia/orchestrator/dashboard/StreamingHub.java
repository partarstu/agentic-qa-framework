// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentActivityEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.GapEvent;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Hands the dashboard's live events to its open streams, a global event to every global stream and an agent's event to that agent's
 * streams, numbering every published event; safe for concurrent use.
 */
@Singleton
public final class StreamingHub {
    private final List<Subscriber> globalSubscribers = new ArrayList<>();
    private final Map<String, List<Subscriber>> agentSubscribers = new HashMap<>();
    private long nextSequence;

    /** Opens a subscription to the global events, which lasts until it is closed. */
    public synchronized @NotNull Subscriber subscribeGlobal() {
        var subscriber = new Subscriber(this::unsubscribeGlobal);
        globalSubscribers.add(subscriber);
        return subscriber;
    }

    /** Opens a subscription to the agent's events, which lasts until it is closed. */
    public synchronized @NotNull Subscriber subscribeAgent(@NotNull String agentId) {
        var subscriber = new Subscriber(closed -> unsubscribeAgent(agentId, closed));
        agentSubscribers.computeIfAbsent(agentId, _ -> new ArrayList<>()).add(subscriber);
        return subscriber;
    }

    public void publishGlobal(@NotNull DashboardEvent event) {
        publish(event, null);
    }

    public void publishAgent(@NotNull String agentId, @NotNull DashboardEvent event) {
        publish(event, agentId);
    }

    /** Discards the events waiting for every open stream. */
    public void shutdown() {
        List<Subscriber> subscribers;
        synchronized (this) {
            subscribers = Stream.concat(globalSubscribers.stream(), agentSubscribers.values().stream().flatMap(List::stream)).toList();
        }
        for (var subscriber : subscribers) {
            subscriber.drain();
        }
    }

    synchronized boolean hasSubscribersOf(@NotNull String agentId) {
        return agentSubscribers.containsKey(agentId);
    }

    private void publish(DashboardEvent event, @Nullable String agentId) {
        List<Subscriber> receivers;
        long sequence;
        synchronized (this) {
            sequence = nextSequence++;
            receivers = List.copyOf(agentId == null ? globalSubscribers : agentSubscribers.getOrDefault(agentId, List.of()));
        }
        for (var subscriber : receivers) {
            subscriber.offer(event, sequence);
        }
    }

    private synchronized void unsubscribeGlobal(Subscriber subscriber) {
        globalSubscribers.remove(subscriber);
    }

    private synchronized void unsubscribeAgent(String agentId, Subscriber subscriber) {
        var subscribers = agentSubscribers.get(agentId);
        if (subscribers == null) {
            return;
        }
        subscribers.remove(subscriber);
        if (subscribers.isEmpty()) {
            agentSubscribers.remove(agentId);
        }
    }

    /** An event of the dashboard's live streams, written as camelCase JSON with the version of the event format. */
    @JsonPropertyOrder({"version", "type"})
    public sealed interface DashboardEvent {
        int VERSION = 1;

        @JsonProperty("version")
        default int version() {
            return VERSION;
        }

        /** The name the event is streamed under. */
        @NotNull String type();

        /** What an agent reported it is doing for a task; a newer one replaces an older one of the same task that was not delivered yet. */
        record AgentActivityEvent(@NotNull String taskId, @NotNull String agentId, @NotNull String text) implements DashboardEvent {
            @JsonProperty("type")
            @Override
            public @NotNull String type() {
                return "agentActivity";
            }
        }

        /** A batch of a task's log lines. */
        record LogBatchEvent(@NotNull String taskId, @NotNull List<LogEntry> entries) implements DashboardEvent {
            public LogBatchEvent {
                entries = List.copyOf(entries);
            }

            @JsonProperty("type")
            @Override
            public @NotNull String type() {
                return "logBatch";
            }
        }

        /** The end of a task, with the failure that ended it. */
        record TaskDoneEvent(@NotNull String taskId, @NotNull String agentId, @NotNull TaskStatus status, @Nullable String errorMessage)
                implements DashboardEvent {
            @JsonProperty("type")
            @Override
            public @NotNull String type() {
                return "taskDone";
            }
        }

        /**
         * The events a stream lost, by their numbers.
         *
         * @param reason why they were lost, e.g. {@code queueOverflow}
         */
        record GapEvent(@NotNull String reason, long since, long until) implements DashboardEvent {
            @JsonProperty("type")
            @Override
            public @NotNull String type() {
                return "gap";
            }
        }

        /** The agents and the running tasks when a stream opens; its JSON carries no type. */
        record SnapshotEvent(@NotNull List<AgentSnapshot> agents, @NotNull List<RunningTaskSnapshot> runningTasks)
                implements DashboardEvent {
            public SnapshotEvent {
                agents = List.copyOf(agents);
                runningTasks = List.copyOf(runningTasks);
            }

            @Override
            public @NotNull String type() {
                return "snapshot";
            }
        }

        /** An agent as the snapshot shows it. */
        record AgentSnapshot(@NotNull String id, @NotNull String name, @NotNull AgentStatus status, @NotNull List<String> runningTaskIds) {
            public AgentSnapshot {
                runningTaskIds = List.copyOf(runningTaskIds);
            }
        }

        /** A running task as the snapshot shows it. */
        record RunningTaskSnapshot(@NotNull String taskId, @NotNull String agentId, @NotNull String description,
                                   @Nullable String currentActivity) {
        }

        /** The end of a stream whose login expired. */
        record AuthErrorEvent() implements DashboardEvent {
            @JsonProperty("type")
            @Override
            public @NotNull String type() {
                return "authError";
            }
        }
    }

    /**
     * The events waiting for one open dashboard stream, at most 256: a newer activity of a task replaces its waiting one in place, and at
     * the limit the oldest event and the new one are lost, the loss marked by a gap event; safe for concurrent use.
     */
    public static final class Subscriber implements AutoCloseable {
        static final int CAPACITY = 256;
        static final String QUEUE_OVERFLOW = "queueOverflow";

        private final Consumer<Subscriber> onClose;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition isNotEmpty = lock.newCondition();
        private final Deque<Slot> waiting = new ArrayDeque<>();
        private final Map<String, Slot> waitingActivityByTask = new HashMap<>();

        Subscriber(@NotNull Consumer<Subscriber> onClose) {
            this.onClose = onClose;
        }

        /**
         * The next event, waiting at most the timeout for one.
         *
         * @throws InterruptedException when the waiting thread is interrupted
         */
        public @NotNull Optional<DashboardEvent> poll(@NotNull Duration timeout) throws InterruptedException {
            lock.lock();
            try {
                long remainingNanos = timeout.toNanos();
                while (waiting.isEmpty()) {
                    if (remainingNanos <= 0) {
                        return Optional.empty();
                    }
                    remainingNanos = isNotEmpty.awaitNanos(remainingNanos);
                }
                var slot = waiting.removeFirst();
                forget(slot);
                return Optional.of(slot.event);
            } finally {
                lock.unlock();
            }
        }

        /** Ends the subscription; the stream gets no further events. */
        @Override
        public void close() {
            onClose.accept(this);
        }

        void offer(@NotNull DashboardEvent event, long sequence) {
            lock.lock();
            try {
                var taskId = activityTaskOf(event);
                var waitingActivity = taskId == null ? null : waitingActivityByTask.get(taskId);
                if (waitingActivity != null) {
                    waitingActivity.event = event;
                    return;
                }
                append(event, sequence);
                isNotEmpty.signal();
            } finally {
                lock.unlock();
            }
        }

        void drain() {
            lock.lock();
            try {
                waiting.clear();
                waitingActivityByTask.clear();
            } finally {
                lock.unlock();
            }
        }

        private void append(DashboardEvent event, long sequence) {
            if (waiting.size() >= CAPACITY) {
                forget(waiting.removeFirst());
                waiting.addLast(new Slot(new GapEvent(QUEUE_OVERFLOW, sequence, sequence)));
                return;
            }
            var slot = new Slot(event);
            waiting.addLast(slot);
            var taskId = activityTaskOf(event);
            if (taskId != null) {
                waitingActivityByTask.put(taskId, slot);
            }
        }

        private void forget(Slot slot) {
            var taskId = activityTaskOf(slot.event);
            if (taskId != null && waitingActivityByTask.get(taskId) == slot) {
                waitingActivityByTask.remove(taskId);
            }
        }

        private static @Nullable String activityTaskOf(DashboardEvent event) {
            return event instanceof AgentActivityEvent activity && !activity.taskId().isEmpty() ? activity.taskId() : null;
        }

        // A place in the queue, whose event a newer activity of the same task replaces.
        private static final class Slot {
            private DashboardEvent event;

            private Slot(DashboardEvent event) {
                this.event = event;
            }
        }
    }
}
