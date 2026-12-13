// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.slf4j.MDC;
import org.quaia.core.a2a.TaskEvents.LogArtifact;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;

import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.quaia.core.a2a.BoundedTaskExecutor.LOGS_ARTIFACT;

/** The log lines of a running task, sent as chunks of its {@code logs} artifact at a fixed interval. Thread-safe. */
final class TaskLogStream {
    static final int MAX_BUFFERED_LOG_LINES = 10_000;
    static final Duration FLUSH_INTERVAL = Duration.ofSeconds(2);
    private static final String LOGS_FILE_NAME = "logs.txt";

    private final TaskEvents events;
    private final LogArtifact artifact = new LogArtifact(UUID.randomUUID().toString(), LOGS_ARTIFACT, LOGS_FILE_NAME);
    private final LogLineBuffer pendingLines = new LogLineBuffer(MAX_BUFFERED_LOG_LINES);

    TaskLogStream(TaskEvents events) {
        this.events = events;
    }

    void add(String line) {
        pendingLines.add(line);
    }

    /** Sends the waiting lines at every interval, from a thread that logs under the task's log context. */
    ScheduledExecutorService startFlushing(Duration interval) {
        var flusher = newSingleThreadScheduledExecutor(Thread.ofPlatform().name("task-log-flush").daemon().factory());
        Map<String, String> logContext = Objects.requireNonNullElse(MDC.getCopyOfContextMap(), Map.of());
        flusher.scheduleWithFixedDelay(() -> {
            MDC.setContextMap(logContext);
            var lines = pendingLines.drain();
            if (!lines.isEmpty()) {
                events.logChunk(artifact, String.join("\n", lines), false);
            }
        }, interval.toMillis(), interval.toMillis(), MILLISECONDS);
        return flusher;
    }

    /** Sends the remaining lines as the last chunk, and an empty last chunk when there are none but earlier chunks were sent. */
    void sendLastChunk() {
        var lines = pendingLines.drain();
        if (!lines.isEmpty() || events.hasSentLogs(artifact)) {
            events.logChunk(artifact, String.join("\n", lines), true);
        }
    }

    /**
     * The log lines of a task that wait to be sent, at most a fixed number of them: when it is full, the oldest line gives way.
     * Thread-safe.
     */
    static final class LogLineBuffer {
        private final int capacity;
        private final ArrayDeque<String> lines;

        LogLineBuffer(int capacity) {
            if (capacity <= 0) {
                throw new IllegalArgumentException("The capacity must be positive, but was %d".formatted(capacity));
            }
            this.capacity = capacity;
            this.lines = new ArrayDeque<>(capacity);
        }

        synchronized void add(String line) {
            if (lines.size() == capacity) {
                lines.removeFirst();
            }
            lines.addLast(line);
        }

        /** Returns the waiting lines in the order they were added and empties the buffer. */
        synchronized List<String> drain() {
            var drained = List.copyOf(lines);
            lines.clear();
            return drained;
        }
    }
}
