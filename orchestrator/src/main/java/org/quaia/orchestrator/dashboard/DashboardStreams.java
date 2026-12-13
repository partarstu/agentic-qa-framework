// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import io.javalin.http.Context;
import io.javalin.http.sse.SseClient;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AgentSnapshot;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.AuthErrorEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.RunningTaskSnapshot;
import org.quaia.orchestrator.dashboard.StreamingHub.DashboardEvent.SnapshotEvent;
import org.quaia.orchestrator.dashboard.StreamingHub.Subscriber;
import org.quaia.orchestrator.dashboard.TaskHistory.TaskStatus;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static io.javalin.http.HttpStatus.UNPROCESSABLE_CONTENT;
import static org.quaia.core.utils.IsoTimestamps.isoUtc;
import static org.quaia.core.utils.JsonMappers.toJson;

/**
 * The dashboard's live streams: the short-lived tokens a browser opens them with, which cannot send a header, and the forwarding of the
 * hub's events with heartbeats until the token expires; each open stream runs on a virtual thread of its own.
 */
@Singleton
final class DashboardStreams implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DashboardStreams.class);
    static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    static final Duration STREAM_TOKEN_LIFETIME = Duration.ofMinutes(5);
    static final String STREAM_TOKEN = "streamToken";
    private static final int STREAM_TOKEN_BYTES = 32;
    private static final String HEARTBEAT = "heartbeat";
    private static final String EMPTY_JSON = "{}";

    private final AgentRegistry registry;
    private final TaskHistory tasks;
    private final StreamingHub hub;
    private final InstantSource clock;
    private final Duration heartbeatInterval;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Instant> expiryByToken = new ConcurrentHashMap<>();
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();

    /** What the stream token route answers: the token and when it expires. */
    record StreamToken(@NotNull String streamToken, @NotNull String expiresAt) {
        @Override
        public @NotNull String toString() {
            return "StreamToken[expiresAt=%s]".formatted(expiresAt);
        }
    }

    @Inject
    DashboardStreams(@NotNull AgentRegistry registry, @NotNull TaskHistory tasks, @NotNull StreamingHub hub) {
        this(registry, tasks, hub, InstantSource.system(), HEARTBEAT_INTERVAL);
    }

    DashboardStreams(@NotNull AgentRegistry registry, @NotNull TaskHistory tasks, @NotNull StreamingHub hub, @NotNull InstantSource clock,
                     @NotNull Duration heartbeatInterval) {
        this.registry = registry;
        this.tasks = tasks;
        this.hub = hub;
        this.clock = clock;
        this.heartbeatInterval = heartbeatInterval;
    }

    /** Issues a random 256-bit token that opens streams for five minutes, dropping the expired tokens. */
    @NotNull StreamToken mint() {
        var bytes = new byte[STREAM_TOKEN_BYTES];
        random.nextBytes(bytes);
        var token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        var now = clock.instant();
        var expiresAt = now.plus(STREAM_TOKEN_LIFETIME);
        expiryByToken.values().removeIf(expiry -> !expiry.isAfter(now));
        expiryByToken.put(token, expiresAt);
        return new StreamToken(token, isoUtc(expiresAt));
    }

    /**
     * The expiry of the stream token the request names in its query.
     *
     * @throws HttpFailure with status 422 when the request names no token, 401 when the token is unknown or expired
     */
    @NotNull Instant tokenExpiryOf(@NotNull Context context) {
        var token = context.queryParam(STREAM_TOKEN);
        if (token == null) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, "%s is required".formatted(STREAM_TOKEN));
        }
        var expiry = expiryByToken.get(token);
        if (expiry == null || !clock.instant().isBefore(expiry)) {
            throw new HttpFailure(UNAUTHORIZED, "Invalid or expired stream token");
        }
        return expiry;
    }

    /** Streams the snapshot of the agents and the running tasks, then the global events. */
    void streamGlobal(@NotNull SseClient client, @NotNull Instant tokenExpiry) {
        client.keepAlive();
        streams.execute(() -> runStream(client, () -> {
            var snapshot = snapshot();
            client.sendEvent(snapshot.type(), toJson(snapshot));
            try (var subscriber = hub.subscribeGlobal()) {
                forward(subscriber, client, tokenExpiry);
            }
        }));
    }

    /** Streams the agent's events, opened by a heartbeat so that a proxy holding the headers until the first bytes releases them. */
    void streamAgent(@NotNull SseClient client, @NotNull String agentId, @NotNull Instant tokenExpiry) {
        client.keepAlive();
        streams.execute(() -> runStream(client, () -> {
            try (var subscriber = hub.subscribeAgent(agentId)) {
                client.sendEvent(HEARTBEAT, EMPTY_JSON);
                forward(subscriber, client, tokenExpiry);
            }
        }));
    }

    /** Every registered agent with its status and running tasks, and every running task with its current activity. */
    @NotNull SnapshotEvent snapshot() {
        var agents = registry.allCards().entrySet().stream()
                .map(entry -> new AgentSnapshot(entry.getKey(), entry.getValue().name(), registry.statusOf(entry.getKey()),
                        registry.runningTasksOf(entry.getKey())))
                .toList();
        var runningTasks = tasks.all().stream()
                .filter(task -> task.status() == TaskStatus.RUNNING)
                .map(task -> new RunningTaskSnapshot(task.taskId(), task.agentId(), task.description(), task.currentActivity()))
                .toList();
        return new SnapshotEvent(agents, runningTasks);
    }

    /**
     * Sends each event under its type until the client goes away, a heartbeat after every interval without one, and ends the stream
     * with {@code authError} once the token expired, checked before every event.
     *
     * @throws InterruptedException when the stream's thread is interrupted while it waits for an event
     */
    void forward(@NotNull Subscriber subscriber, @NotNull SseClient client, @NotNull Instant tokenExpiry) throws InterruptedException {
        while (!client.terminated()) {
            if (!clock.instant().isBefore(tokenExpiry)) {
                var authError = new AuthErrorEvent();
                client.sendEvent(authError.type(), toJson(authError));
                return;
            }
            var event = subscriber.poll(heartbeatInterval);
            if (event.isPresent()) {
                DashboardEvent received = event.get();
                client.sendEvent(received.type(), toJson(received));
            } else {
                client.sendEvent(HEARTBEAT, EMPTY_JSON);
            }
        }
    }

    @Override
    public void close() {
        streams.shutdownNow();
    }

    private static void runStream(SseClient client, StreamWork work) {
        try {
            work.run();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            LOG.warn("A dashboard stream ended with a failure", e);
            if (e instanceof Error error) {
                throw error;
            }
        } finally {
            client.close();
        }
    }

    @FunctionalInterface
    private interface StreamWork {
        void run() throws InterruptedException;
    }
}
