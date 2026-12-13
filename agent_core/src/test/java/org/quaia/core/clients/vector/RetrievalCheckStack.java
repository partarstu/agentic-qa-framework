// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static java.lang.ProcessBuilder.Redirect.appendTo;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * The retrieval check's Docker stack of one run: a real Qdrant and the chosen embedding service on fresh volumes, and the chosen sync job
 * run once per source; closing it removes its containers, network and volumes.
 */
final class RetrievalCheckStack implements AutoCloseable {
    static final int QDRANT_PORT = 16333;
    static final int EMBEDDING_PORT = 18080;
    static final String COMPOSE_FILE = "docker-compose.retrieval.yml";
    static final Duration UP_TIMEOUT = Duration.ofMinutes(30);
    static final Duration SYNC_TIMEOUT = Duration.ofMinutes(60);
    static final Duration QDRANT_READY_TIMEOUT = Duration.ofMinutes(2);
    private static final Logger LOG = LoggerFactory.getLogger(RetrievalCheckStack.class);
    private static final String PROJECT_NAME = "retrieval";
    private static final Duration DOWN_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration IMAGE_INSPECTION_TIMEOUT = Duration.ofMinutes(1);
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(2);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);
    private static final int HTTP_OK = 200;
    private static final String IMAGES_MISSING = """
            Images not found locally: %s; the Java ones are built by `mvn clean package -pl rag_sync,embedding_service -am -DskipTests \
            -P linux`, then `docker compose -f migration/compose/docker-compose.java-stack.yml --profile ml build rag_sync_local \
            embedding-service`""";

    private final Path directory;
    private final Map<String, String> variables;
    private final Path log;
    private final CommandRunner commands;
    private final Predicate<URI> readiness;

    /** Runs a command with the environment, its output appended to the log, and returns its exit code. */
    @FunctionalInterface
    interface CommandRunner {
        int run(@NotNull List<String> command, @NotNull Map<String, String> environment, @NotNull Duration timeout, @NotNull Path log);
    }

    /** The images, collections and double ports the compose file names, as it reads them from its variables. */
    record Variables(@NotNull String embeddingImage, @NotNull String ragSyncImage, @NotNull String sharepointCollection,
                     @NotNull String confluenceCollection, int graphPort, int confluencePort) {

        Map<String, String> asEnvironment() {
            return Map.of("EMBEDDING_IMAGE", embeddingImage, "RAG_SYNC_IMAGE", ragSyncImage, "SHAREPOINT_COLLECTION", sharepointCollection,
                    "CONFLUENCE_COLLECTION", confluenceCollection, "RETRIEVAL_QDRANT_PORT", String.valueOf(QDRANT_PORT),
                    "RETRIEVAL_EMBEDDING_PORT", String.valueOf(EMBEDDING_PORT), "GRAPH_PORT", String.valueOf(graphPort),
                    "CONFLUENCE_PORT", String.valueOf(confluencePort));
        }
    }

    RetrievalCheckStack(@NotNull Path directory, @NotNull Variables variables, @NotNull Path log, @NotNull CommandRunner commands,
                        @NotNull Predicate<URI> readiness) {
        this.directory = directory;
        this.variables = variables.asEnvironment();
        this.log = log;
        this.commands = commands;
        this.readiness = readiness;
    }

    /** The stack of the compose file in the directory, run by Docker on this machine, its output in the log. */
    static @NotNull RetrievalCheckStack onDocker(@NotNull Path directory, @NotNull Variables variables, @NotNull Path log) {
        return new RetrievalCheckStack(directory, variables, log, RetrievalCheckStack::runProcess, RetrievalCheckStack::answersOk);
    }

    /**
     * Stops unless both chosen images exist locally, naming how the Java ones are built.
     *
     * @throws IllegalStateException naming every missing image
     */
    void requireImages() {
        var missing = new ArrayList<String>();
        for (var image : List.of(variables.get("EMBEDDING_IMAGE"), variables.get("RAG_SYNC_IMAGE"))) {
            if (commands.run(List.of("docker", "image", "inspect", image), Map.of(), IMAGE_INSPECTION_TIMEOUT, log) != 0) {
                missing.add(image);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(IMAGES_MISSING.formatted(String.join(", ", missing)));
        }
    }

    /**
     * Removes what an earlier run left, starts Qdrant and the embedding service on fresh volumes and waits until both answer.
     *
     * @throws IllegalStateException if the stack does not start or a service is not ready in time
     */
    void start() {
        if (compose(DOWN_TIMEOUT, "down", "-v", "--remove-orphans") != 0) {
            throw new IllegalStateException("The stack of an earlier run could not be removed; see %s".formatted(log));
        }
        if (compose(UP_TIMEOUT.plusMinutes(1), "up", "-d", "--wait", "--wait-timeout", String.valueOf(UP_TIMEOUT.toSeconds()), "qdrant",
                "embedding") != 0) {
            throw new IllegalStateException("The check stack did not start; see %s".formatted(log));
        }
        awaitReady(URI.create("http://127.0.0.1:%d/readyz".formatted(QDRANT_PORT)), QDRANT_READY_TIMEOUT);
        awaitReady(URI.create("http://127.0.0.1:%d/ready".formatted(EMBEDDING_PORT)), UP_TIMEOUT);
    }

    /**
     * Runs the sync job once with the arguments, which name the source and its scope.
     *
     * @throws IllegalStateException if the job exits with an error
     */
    void runJob(@NotNull List<String> arguments) {
        var command = new ArrayList<>(List.of("run", "--rm", "job"));
        command.addAll(arguments);
        int exitCode = compose(SYNC_TIMEOUT, command.toArray(String[]::new));
        if (exitCode != 0) {
            throw new IllegalStateException("The sync `%s` exited with %d; see %s".formatted(String.join(" ", arguments), exitCode, log));
        }
    }

    /** Removes the stack's containers, network and volumes. */
    @Override
    public void close() {
        if (compose(DOWN_TIMEOUT, "down", "-v", "--remove-orphans") != 0) {
            throw new IllegalStateException("The check stack was not torn down cleanly; see %s".formatted(log));
        }
    }

    @NotNull List<String> composeCommand(@NotNull String... arguments) {
        var command = new ArrayList<>(List.of("docker", "compose", "--project-directory", directory.toString(), "-p", PROJECT_NAME, "-f",
                directory.resolve(COMPOSE_FILE).toString(), "--profile", "job"));
        command.addAll(List.of(arguments));
        return List.copyOf(command);
    }

    private int compose(Duration timeout, String... arguments) {
        return commands.run(composeCommand(arguments), variables, timeout, log);
    }

    void awaitReady(@NotNull URI uri, @NotNull Duration timeout) {
        var deadline = Instant.now().plus(timeout);
        while (!readiness.test(uri)) {
            if (!Instant.now().isBefore(deadline)) {
                throw new IllegalStateException("%s was not ready within %d s".formatted(uri, timeout.toSeconds()));
            }
            sleep(POLL_INTERVAL);
        }
    }

    static int runProcess(@NotNull List<String> command, @NotNull Map<String, String> environment, @NotNull Duration timeout,
                          @NotNull Path log) {
        LOG.info("Running `{}`...", String.join(" ", command));
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(appendTo(log.toFile()));
        builder.environment().putAll(environment);
        try {
            var process = builder.start();
            if (!process.waitFor(timeout.toMillis(), MILLISECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("`%s` did not end within %d s".formatted(String.join(" ", command), timeout.toSeconds()));
            }
            return process.exitValue();
        } catch (IOException e) {
            throw new UncheckedIOException("`%s` could not be started".formatted(String.join(" ", command)), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while `%s` ran".formatted(String.join(" ", command)), e);
        }
    }

    // Polled from the host, so that the check needs no probe tool inside the chosen images.
    private static boolean answersOk(URI uri) {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri).timeout(PROBE_TIMEOUT).GET().build();
            return client.send(request, BodyHandlers.discarding()).statusCode() == HTTP_OK;
        } catch (IOException e) {
            LOG.debug("{} does not answer yet: {}", uri, e.toString());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while probing %s".formatted(uri), e);
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the check stack", e);
        }
    }
}
