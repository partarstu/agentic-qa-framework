// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Minimal A2A test client over the JDK {@link HttpClient}. It sends JSON-RPC requests to the agent's main endpoint and
 * parses the Server-Sent Events stream that streaming methods answer with — the SSE-parsing client the integration suite
 * needs and which the production code does not provide. Non-streaming calls return the raw JSON-RPC response; streaming
 * calls return a live {@link SseStream} whose {@code result} payloads can be awaited as they arrive.
 */
public class A2aTestClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final String baseUrl;

    public A2aTestClient(@NotNull String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public record Response(int status, @NotNull String body) {
    }

    public Response get(@NotNull String path, @Nullable String bearerToken) {
        return sendForString(withAuth(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET(), bearerToken).build());
    }

    public Response postRpc(@NotNull String jsonRpcBody, @Nullable String bearerToken) {
        return sendForString(rpcRequest(jsonRpcBody, bearerToken));
    }

    public SseStream openSse(@NotNull String jsonRpcBody, @Nullable String bearerToken) {
        try {
            HttpResponse<InputStream> response =
                    httpClient.send(rpcRequest(jsonRpcBody, bearerToken), HttpResponse.BodyHandlers.ofInputStream());
            return new SseStream(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while opening the SSE stream", e);
        }
    }

    /** Streams the request and returns every event up to the first one that puts the task into the terminal state. */
    public @NotNull List<JsonNode> runToTheEnd(@NotNull String jsonRpcBody, @Nullable String bearerToken, @NotNull String terminalState,
                                               @NotNull Duration timeout) {
        try (SseStream stream = openSse(jsonRpcBody, bearerToken)) {
            if (stream.await(A2aTaskEvents.inState(terminalState), timeout).isEmpty()) {
                throw new AssertionError("The task did not reach %s within %s: %s".formatted(terminalState, timeout, stream.received()));
            }
            return stream.received();
        }
    }

    /** The {@code SendStreamingMessage} request of a user message with the text as its one part, as the orchestrator sends a task. */
    public static @NotNull String messageStreamRequest(@NotNull String text) {
        return messageStreamRequest(List.of(Map.of("text", text)));
    }

    /** The {@code SendStreamingMessage} request of a user message with the text and then the data object as its parts. */
    public static @NotNull String messageStreamRequest(@NotNull String text, @NotNull Map<String, ?> data) {
        return messageStreamRequest(List.of(Map.of("text", text), Map.of("data", data)));
    }

    /** The {@code SendStreamingMessage} request of a user message with the data object as its one part, as a test case is sent. */
    public static @NotNull String messageStreamRequest(@NotNull Map<String, ?> data) {
        return messageStreamRequest(List.of(Map.of("data", data)));
    }

    /** The {@code CancelTask} request of the task. */
    public static @NotNull String cancelRequest(@NotNull String taskId) {
        return rpcRequest("CancelTask", Map.of("id", taskId), taskId);
    }

    private static String messageStreamRequest(List<Map<String, ?>> parts) {
        var message = Map.of("messageId", "msg-1", "role", "ROLE_USER", "parts", parts);
        return rpcRequest("SendStreamingMessage", Map.of("message", message), parts.getFirst().get("text"));
    }

    private static String rpcRequest(String method, Map<String, ?> params, Object subject) {
        var request = Map.of("jsonrpc", "2.0", "method", method, "id", 1, "params", params);
        try {
            return MAPPER.writeValueAsString(request);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write the request of %s".formatted(subject), e);
        }
    }

    public static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not find a free port", e);
        }
    }

    private HttpRequest rpcRequest(@NotNull String body, @Nullable String bearerToken) {
        return withAuth(HttpRequest.newBuilder(URI.create(baseUrl + "/"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8)), bearerToken).build();
    }

    private static HttpRequest.Builder withAuth(@NotNull HttpRequest.Builder builder, @Nullable String bearerToken) {
        return bearerToken == null ? builder : builder.header("Authorization", "Bearer " + bearerToken);
    }

    private Response sendForString(@NotNull HttpRequest request) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
            return new Response(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending the request", e);
        }
    }

    /**
     * A live Server-Sent Events stream. A daemon thread reads {@code data:} frames as they arrive, parses the JSON-RPC
     * {@code result} payload of each, and makes them available for the test to await. Closing it stops the reader and
     * releases the underlying connection.
     */
    public static final class SseStream implements AutoCloseable {
        private static final String DATA_PREFIX = "data:";

        private final InputStream source;
        private final Thread reader;
        private final LinkedBlockingQueue<JsonNode> pending = new LinkedBlockingQueue<>();
        // Only the test thread touches this (via await/received), so a plain list is enough.
        private final List<JsonNode> received = new ArrayList<>();

        private SseStream(@NotNull InputStream source) {
            this.source = source;
            this.reader = new Thread(this::readLoop, "a2a-sse-reader");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        private void readLoop() {
            try (BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(source, UTF_8))) {
                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    if (line.startsWith(DATA_PREFIX)) {
                        String json = line.substring(DATA_PREFIX.length()).trim();
                        if (!json.isEmpty()) {
                            JsonNode root = MAPPER.readTree(json);
                            pending.put(root.has("result") ? root.get("result") : root);
                        }
                    }
                }
            } catch (IOException e) {
                // The stream was closed by the server or by close(); nothing left to read.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * Returns the first event (already seen, or arriving within {@code timeout}) whose {@code result} payload matches
         * {@code predicate}. Events polled while waiting are retained, so a later await can still observe them.
         */
        public Optional<JsonNode> await(@NotNull Predicate<JsonNode> predicate, @NotNull Duration timeout) {
            for (JsonNode event : received) {
                if (predicate.test(event)) {
                    return Optional.of(event);
                }
            }
            long deadlineNanos = System.nanoTime() + timeout.toNanos();
            try {
                while (true) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0) {
                        return Optional.empty();
                    }
                    JsonNode event = pending.poll(remainingNanos, TimeUnit.NANOSECONDS);
                    if (event == null) {
                        return Optional.empty();
                    }
                    received.add(event);
                    if (predicate.test(event)) {
                        return Optional.of(event);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }

        @NotNull
        public List<JsonNode> received() {
            return List.copyOf(received);
        }

        @Override
        public void close() {
            reader.interrupt();
            try {
                source.close();
            } catch (IOException e) {
                // Best-effort cleanup; the stream is being discarded.
            }
        }
    }
}
