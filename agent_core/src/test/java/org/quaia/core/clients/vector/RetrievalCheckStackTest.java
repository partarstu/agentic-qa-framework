// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.quaia.core.clients.vector.RetrievalCheckStack.Variables;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetrievalCheckStackTest {
    private static final Variables VARIABLES = new Variables("java-embedding:1", "java-rag-sync:1", "sharepoint_v2", "confluence_v2", 41001,
            41002);

    @TempDir
    private Path directory;
    private final List<List<String>> commands = new ArrayList<>();
    private final List<Map<String, String>> environments = new ArrayList<>();
    private final List<URI> probes = new ArrayList<>();

    @Test
    void composeCommand_shouldNameTheProjectTheComposeFileInTheDataDirectoryAndTheJobProfile() {
        var composeFile = directory.resolve("docker-compose.retrieval.yml").toString();

        assertThat(stack(_ -> 0).composeCommand("down", "-v")).containsExactly("docker", "compose", "--project-directory",
                directory.toString(), "-p", "retrieval", "-f", composeFile, "--profile", "job", "down", "-v");
    }

    @Test
    void start_shouldRemoveAnEarlierStackThenStartQdrantAndTheEmbeddingServiceAndPollBothFromTheHost() {
        stack(_ -> 0).start();

        assertThat(commands).extracting(RetrievalCheckStackTest::composeArguments).containsExactly(
                List.of("down", "-v", "--remove-orphans"),
                List.of("up", "-d", "--wait", "--wait-timeout", "1800", "qdrant", "embedding"));
        assertThat(probes).containsExactly(URI.create("http://127.0.0.1:16333/readyz"), URI.create("http://127.0.0.1:18080/ready"));
    }

    @Test
    void start_shouldGiveComposeTheImagesCollectionsAndPortsAsVariables() {
        stack(_ -> 0).start();

        assertThat(environments.getFirst()).containsExactlyInAnyOrderEntriesOf(Map.of("EMBEDDING_IMAGE", "java-embedding:1",
                "RAG_SYNC_IMAGE", "java-rag-sync:1", "SHAREPOINT_COLLECTION", "sharepoint_v2", "CONFLUENCE_COLLECTION", "confluence_v2",
                "RETRIEVAL_QDRANT_PORT", "16333", "RETRIEVAL_EMBEDDING_PORT", "18080", "GRAPH_PORT", "41001", "CONFLUENCE_PORT", "41002"));
    }

    @Test
    void start_shouldFail_whenAnEarlierStackCannotBeRemoved() {
        assertThatThrownBy(() -> stack(command -> command.contains("down") ? 1 : 0).start())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("The stack of an earlier run could not be removed");
        assertThat(commands).hasSize(1);
    }

    @Test
    void start_shouldFail_whenTheStackDoesNotStart() {
        assertThatThrownBy(() -> stack(command -> command.contains("up") ? 1 : 0).start())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("The check stack did not start");
        assertThat(probes).isEmpty();
    }

    @Test
    void awaitReady_shouldFailWithTheUrl_whenTheServiceDoesNotAnswerInTime() {
        var stack = new RetrievalCheckStack(directory, VARIABLES, log(), (_, _, _, _) -> 0, uri -> probes.add(uri) && false);
        var uri = URI.create("http://127.0.0.1:1/ready");

        assertThatThrownBy(() -> stack.awaitReady(uri, Duration.ZERO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("http://127.0.0.1:1/ready was not ready within 0 s");
        assertThat(probes).containsExactly(uri);
    }

    @Test
    void awaitReady_shouldReturn_onceTheServiceAnswers() {
        var answers = new ArrayList<>(List.of(false, true));
        var stack = new RetrievalCheckStack(directory, VARIABLES, log(), (_, _, _, _) -> 0, _ -> answers.removeFirst());

        stack.awaitReady(URI.create("http://127.0.0.1:1/ready"), Duration.ofMinutes(1));

        assertThat(answers).isEmpty();
    }

    @Test
    void runJob_shouldRunTheJobOnceWithTheArguments_andRemoveItsContainer() {
        stack(_ -> 0).runJob(List.of("confluence", "--space-key", "HARNESSDOC"));

        assertThat(composeArguments(commands.getFirst())).containsExactly("run", "--rm", "job", "confluence", "--space-key", "HARNESSDOC");
    }

    @Test
    void runJob_shouldFailWithTheSyncAndItsExitCode_whenTheJobFails() {
        assertThatThrownBy(() -> stack(_ -> 2).runJob(List.of("sharepoint", "--drive-id", "d")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("The sync `sharepoint --drive-id d` exited with 2");
    }

    @Test
    void close_shouldRemoveTheContainersNetworkAndVolumes() {
        stack(_ -> 0).close();

        assertThat(composeArguments(commands.getFirst())).containsExactly("down", "-v", "--remove-orphans");
    }

    @Test
    void close_shouldFail_whenTheStackIsNotTornDownCleanly() {
        assertThatThrownBy(() -> stack(_ -> 1).close())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("The check stack was not torn down cleanly");
    }

    @Test
    void requireImages_shouldInspectBothImages_andNameEveryMissingOneWithHowTheJavaOnesAreBuilt() {
        var stack = stack(command -> command.getLast().equals("java-rag-sync:1") ? 1 : 0);

        assertThatThrownBy(stack::requireImages)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Images not found locally: java-rag-sync:1; the Java ones are built by `mvn clean package");
        assertThat(commands).containsExactly(List.of("docker", "image", "inspect", "java-embedding:1"),
                List.of("docker", "image", "inspect", "java-rag-sync:1"));
    }

    @Test
    void requireImages_shouldPass_whenBothImagesExist() {
        stack(_ -> 0).requireImages();

        assertThat(commands).hasSize(2);
    }

    @Test
    void runProcess_shouldAppendTheOutputToTheLogAndReturnTheExitCode() throws IOException {
        var log = log();
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        int exitCode = RetrievalCheckStack.runProcess(List.of(java, "-version"), Map.of("RETRIEVAL_CHECK_PROBE", "1"),
                Duration.ofMinutes(1), log);

        assertThat(exitCode).isZero();
        assertThat(Files.readString(log, UTF_8)).contains("version");
    }

    @Test
    void runProcess_shouldFail_whenTheCommandCannotBeStarted() {
        assertThatThrownBy(() -> RetrievalCheckStack.runProcess(List.of("no-such-command-of-the-check"), Map.of(), Duration.ofMinutes(1),
                log()))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessage("`no-such-command-of-the-check` could not be started");
    }

    private RetrievalCheckStack stack(ToIntFunction<List<String>> exitCodes) {
        return new RetrievalCheckStack(directory, VARIABLES, log(), (command, environment, _, _) -> {
            commands.add(command);
            environments.add(environment);
            return exitCodes.applyAsInt(command);
        }, uri -> probes.add(uri));
    }

    private Path log() {
        return directory.resolve("run.log");
    }

    private static List<String> composeArguments(List<String> command) {
        return command.subList(10, command.size());
    }
}
