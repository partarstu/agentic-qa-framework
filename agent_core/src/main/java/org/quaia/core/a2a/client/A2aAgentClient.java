// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a.client;

import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.client.http.A2ACardResolver;
import org.a2aproject.sdk.client.http.JdkA2AHttpClient;
import org.a2aproject.sdk.client.http.SSEParserConfig;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfigBuilder;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Objects.requireNonNullElse;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_REJECTED;
import static org.quaia.core.a2a.TaskRequest.textOf;
import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpVersionFor;

/**
 * The calling side of A2A for every agent and service: fetching and probing an agent's card, streaming a message to the agent and
 * cancelling its task. Thread-safe: every call runs on an HTTP client of its own, shut down when the call ends or runs out of time.
 */
public final class A2aAgentClient {
    private static final Logger LOG = LoggerFactory.getLogger(A2aAgentClient.class);
    private static final String CARD_PATH = "/.well-known/agent-card.json";
    private static final int HTTP_OK = 200;
    static final String TIMED_OUT = "timed out";
    /** The most characters one streamed line or event may hold: an unscaled 4K screenshot of the UI agent in base64 fits. */
    static final int MAX_EVENT_CHARS = 64 * 1024 * 1024;

    private final Function<String, HttpClient> httpClients;
    private final SSEParserConfig eventLimits;

    public A2aAgentClient() {
        this(url -> HttpClient.newBuilder().version(httpVersionFor(url)).build());
    }

    /** Runs every call on the HTTP client that the function creates for the URL the call goes to. */
    public A2aAgentClient(@NotNull Function<String, HttpClient> httpClients) {
        this(httpClients, MAX_EVENT_CHARS);
    }

    A2aAgentClient(@NotNull Function<String, HttpClient> httpClients, int maxEventChars) {
        this.httpClients = httpClients;
        this.eventLimits = SSEParserConfig.builder().maxLineLength(maxEventChars).maxBufferChars(maxEventChars).build();
    }

    public static @NotNull String cardUrlOf(@NotNull String baseUrl) {
        return "%s%s".formatted(baseUrl, CARD_PATH);
    }

    /**
     * Fetches the card that the agent serves below its base URL, sending the headers with the request.
     *
     * @throws TimeoutException when the card does not arrive within the timeout
     * @throws A2aCallException when the agent cannot be reached or answers with no card
     */
    public @NotNull AgentCard fetchCard(@NotNull String baseUrl, @NotNull Map<String, String> headers, @NotNull Duration timeout)
            throws TimeoutException, InterruptedException {
        return callWithin(baseUrl, timeout, httpClient -> A2ACardResolver.builder()
                .httpClient(new JdkA2AHttpClient(httpClient))
                .baseUrl(baseUrl)
                .authHeaders(headers)
                .build()
                .getAgentCard());
    }

    /** Tells whether the agent answers the request for its card with status 200 within the timeout. */
    public boolean isReachable(@NotNull String baseUrl, @NotNull Duration timeout) throws InterruptedException {
        try {
            int status = callWithin(baseUrl, timeout,
                    httpClient -> new JdkA2AHttpClient(httpClient).createGet().url(cardUrlOf(baseUrl)).get().status());
            return status == HTTP_OK;
        } catch (TimeoutException | A2aCallException _) {
            return false;
        }
    }

    /** Sends the message with the headers to the agent and returns the events it answers with, as a stream the caller closes. */
    public @NotNull AgentStream send(@NotNull AgentCard card, @NotNull Message message, @NotNull Map<String, String> headers) {
        return AgentStream.started(httpClientFor(interfaceUrlOf(card)), eventLimits, card, message, headers);
    }

    /** Asks the agent to cancel the task and tells whether it answered that the task is cancelled; a failure is logged as a warning. */
    public boolean cancel(@NotNull AgentCard card, @NotNull String taskId, @NotNull Map<String, String> headers,
                          @NotNull Duration timeout) throws InterruptedException {
        Task task;
        try {
            task = callWithin(interfaceUrlOf(card), timeout, httpClient -> {
                try (var client = clientFor(card, new JdkA2AHttpClient(httpClient, eventLimits), headers)) {
                    return client.cancelTask(new CancelTaskParams(taskId), null);
                }
            });
        } catch (TimeoutException | A2aCallException e) {
            LOG.warn("Failed to cancel task {}: {}", taskId, e.getMessage());
            return false;
        }
        var status = task.status();
        if (status.state() != TASK_STATE_CANCELED) {
            LOG.warn("Task cancellation failed: got status {} and message {}", status.state(), statusTextOf(status));
            return false;
        }
        LOG.info("Task {} cancellation request sent successfully.", taskId);
        return true;
    }

    private static Client clientFor(AgentCard card, JdkA2AHttpClient httpClient, Map<String, String> headers) throws A2AClientException {
        var transport = new JSONRPCTransportConfigBuilder()
                .httpClient(httpClient)
                .addInterceptor(new HeaderInterceptor(headers))
                .build();
        return Client.builder(card).withTransport(JSONRPCTransport.class, transport).build();
    }

    private <T> T callWithin(String url, Duration timeout, HttpCall<T> call) throws TimeoutException, InterruptedException {
        try (var httpClient = httpClientFor(url);
             var executor = newVirtualThreadPerTaskExecutor()) {
            var result = executor.submit(() -> call.on(httpClient));
            try {
                return result.get(timeout.toNanos(), NANOSECONDS);
            } catch (TimeoutException e) {
                throw new TimeoutException(TIMED_OUT);
            } catch (ExecutionException e) {
                switch (e.getCause()) {
                    case Error error -> throw error;
                    case A2aCallException failure -> throw failure;
                    case Throwable cause -> throw new A2aCallException(cause);
                }
            } finally {
                result.cancel(true);
                httpClient.shutdownNow();
            }
        }
    }

    private HttpClient httpClientFor(String url) {
        try {
            return httpClients.apply(url);
        } catch (IllegalArgumentException e) {
            throw new A2aCallException(e);
        }
    }

    private static String interfaceUrlOf(AgentCard card) {
        return card.supportedInterfaces().isEmpty() ? "" : card.supportedInterfaces().getFirst().url();
    }

    /** The text parts of the status's message, trimmed and joined by line breaks; empty without a message. */
    public static @NotNull String statusTextOf(@NotNull TaskStatus status) {
        return status.message() == null ? "" : textOf(status.message()).orElse("");
    }

    @FunctionalInterface
    private interface HttpCall<T> {
        T on(HttpClient httpClient) throws Exception;
    }

    private static final class HeaderInterceptor extends ClientCallInterceptor {
        private final Map<String, String> addedHeaders;

        private HeaderInterceptor(Map<String, String> addedHeaders) {
            this.addedHeaders = Map.copyOf(addedHeaders);
        }

        @Override
        public PayloadAndHeaders intercept(String methodName, @Nullable Object payload, Map<String, String> headers,
                                           @Nullable AgentCard agentCard, @Nullable ClientCallContext clientCallContext) {
            var allHeaders = new HashMap<>(headers);
            allHeaders.putAll(addedHeaders);
            return new PayloadAndHeaders(payload, allHeaders);
        }
    }

    /** An A2A call to an agent that failed: the agent could not be reached, refused the call or answered something unreadable. */
    public static final class A2aCallException extends RuntimeException {
        A2aCallException(@NotNull Throwable cause) {
            super(cause);
        }
    }

    /**
     * The events an agent answers one message with, in the order they arrive, read by one caller at a time. Closing the stream stops the
     * call and shuts its HTTP client down.
     */
    public static final class AgentStream implements AutoCloseable {
        private static final Set<TaskState> TERMINAL_STATES = EnumSet.of(TASK_STATE_COMPLETED, TASK_STATE_FAILED, TASK_STATE_REJECTED);
        private final BlockingQueue<Signal> signals = new LinkedBlockingQueue<>();
        private final AtomicBoolean terminated = new AtomicBoolean();
        private final CountDownLatch end = new CountDownLatch(1);
        private final ExecutorService sender = newVirtualThreadPerTaskExecutor();
        private final HttpClient httpClient;
        private final SSEParserConfig eventLimits;
        private boolean ended;

        private AgentStream(HttpClient httpClient, SSEParserConfig eventLimits) {
            this.httpClient = httpClient;
            this.eventLimits = eventLimits;
        }

        static @NotNull AgentStream started(@NotNull HttpClient httpClient, @NotNull SSEParserConfig eventLimits, @NotNull AgentCard card,
                                            @NotNull Message message, @NotNull Map<String, String> headers) {
            var stream = new AgentStream(httpClient, eventLimits);
            stream.sender.execute(() -> stream.send(card, message, headers));
            return stream;
        }

        /**
         * Waits up to the timeout for the next event and returns it, or nothing once the agent has ended the stream.
         *
         * @throws TimeoutException when no event arrives within the timeout
         * @throws A2aCallException when the call failed or the stream broke
         */
        public @NotNull Optional<ClientEvent> next(@NotNull Duration timeout) throws TimeoutException, InterruptedException {
            if (ended) {
                return Optional.empty();
            }
            switch (signals.poll(timeout.toNanos(), NANOSECONDS)) {
                case null -> throw new TimeoutException(TIMED_OUT);
                case Arrived(var event) -> {
                    return Optional.of(event);
                }
                case Ended() -> {
                    ended = true;
                    return Optional.empty();
                }
                case Failed(Error error) -> {
                    ended = true;
                    throw error;
                }
                case Failed(var cause) -> {
                    ended = true;
                    throw new A2aCallException(cause);
                }
            }
        }

        /**
         * Reads the events until the task reaches a terminal state, the agent ends the stream or the timeout has passed, handing each
         * event to the listener before it is recorded; the timeout is measured on the clock.
         *
         * @throws TimeoutException when no event arrives before the timeout has passed
         * @throws A2aCallException when the call failed or the stream broke
         */
        public @NotNull FollowedTask follow(@NotNull Duration timeout, @NotNull InstantSource clock,
                                            @NotNull Consumer<? super ClientEvent> listener) throws TimeoutException, InterruptedException {
            var deadline = clock.instant().plus(timeout);
            var artifacts = new ArrayList<Artifact>();
            TaskStatus status = null;
            String taskId = null;
            while (true) {
                var timeLeft = Duration.between(clock.instant(), deadline);
                if (!timeLeft.isPositive()) {
                    return new FollowedTask(FollowedTask.End.DEADLINE_PASSED, status, taskId, artifacts);
                }
                var next = next(timeLeft);
                if (next.isEmpty()) {
                    return new FollowedTask(FollowedTask.End.STREAM_CLOSED, status, taskId, artifacts);
                }
                var event = next.get();
                listener.accept(event);
                switch (event) {
                    case TaskEvent taskEvent -> {
                        status = taskEvent.getTask().status();
                        taskId = taskEvent.getTask().id();
                        artifacts.addAll(requireNonNullElse(taskEvent.getTask().artifacts(), List.of()));
                    }
                    case TaskUpdateEvent update -> {
                        switch (update.getUpdateEvent()) {
                            case TaskStatusUpdateEvent statusUpdate -> {
                                status = statusUpdate.status();
                                taskId = statusUpdate.taskId();
                                if (isTerminal(status.state())) {
                                    return new FollowedTask(FollowedTask.End.TERMINAL_STATUS, status, taskId, artifacts);
                                }
                            }
                            case TaskArtifactUpdateEvent artifactUpdate -> artifacts.add(artifactUpdate.artifact());
                        }
                    }
                    case MessageEvent _ -> {
                    }
                }
            }
        }

        /** Whether a task in the state has ended: completed, failed or rejected. */
        public static boolean isTerminal(@NotNull TaskState state) {
            return TERMINAL_STATES.contains(state);
        }

        @Override
        public void close() {
            httpClient.shutdownNow();
            sender.shutdownNow();
            sender.close();
            httpClient.close();
        }

        private void send(AgentCard card, Message message, Map<String, String> headers) {
            try (var client = A2aAgentClient.clientFor(card, new JdkA2AHttpClient(httpClient, eventLimits), headers)) {
                client.sendMessage(message, List.of((event, _) -> signals.add(new Arrived(event))), this::terminate, null);
                if (!card.capabilities().streaming()) {
                    terminate(null);
                }
                // The client stays open until the stream ends or the caller closes it.
                end.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException | Error e) {
                terminate(e);
            }
        }

        private void terminate(@Nullable Throwable failure) {
            if (terminated.compareAndSet(false, true)) {
                signals.add(failure == null ? new Ended() : new Failed(failure));
                end.countDown();
            }
        }

        /**
         * What a stream told about its task when it was followed to its end: how it ended, the last status, the task's id and every
         * artifact in the order it arrived.
         */
        public record FollowedTask(@NotNull End end, @Nullable TaskStatus status, @Nullable String taskId,
                                   @NotNull List<Artifact> artifacts) {
            public FollowedTask {
                artifacts = List.copyOf(artifacts);
            }

            public enum End {
                TERMINAL_STATUS, STREAM_CLOSED, DEADLINE_PASSED
            }
        }

        private sealed interface Signal permits Arrived, Ended, Failed {
        }

        private record Arrived(ClientEvent event) implements Signal {
        }

        private record Ended() implements Signal {
        }

        private record Failed(Throwable cause) implements Signal {
        }
    }
}
