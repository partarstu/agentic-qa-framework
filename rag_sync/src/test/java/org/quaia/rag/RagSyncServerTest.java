// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import io.avaje.inject.BeanScope;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import picocli.CommandLine;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.environment;

class RagSyncServerTest {
    private BeanScope scope;
    private Javalin server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
        if (scope != null) {
            scope.close();
        }
    }

    @Test
    void start_shouldServeOnTheGivenPort() throws Exception {
        int port = freePort();

        server = RagSyncServer.start(scopeWith(Map.of("PORT", "1")), port);

        assertThat(health(port).statusCode()).isEqualTo(200);
    }

    @Test
    void start_shouldServeOnTheConfiguredPort_whenNoPortIsGiven() throws Exception {
        int port = freePort();

        server = RagSyncServer.start(scopeWith(Map.of("PORT", String.valueOf(port))), null);

        assertThat(server.port()).isEqualTo(port);
        assertThat(health(port).body()).isEqualTo("{\"status\":\"ok\"}");
    }

    @Test
    void portOption_shouldBeParsedAsAnInteger() {
        var parseResult = new CommandLine(new RagSyncServer()).parseArgs("--port", "8085");

        assertThat(parseResult.matchedOptionValue("--port", 0)).isEqualTo(8085);
    }

    @Test
    void execute_shouldExitWithAUsageError_whenThePortIsNoInteger() {
        var standardError = new StringWriter();
        var commandLine = new CommandLine(new RagSyncServer()).setErr(new PrintWriter(standardError, true));

        assertThat(commandLine.execute("--port", "eighty")).isEqualTo(2);
        assertThat(standardError.toString()).contains("--port");
    }

    @Test
    void execute_shouldPrintTheUsageAndSucceed_whenHelpIsRequested() {
        var standardOutput = new StringWriter();
        var commandLine = new CommandLine(new RagSyncServer()).setOut(new PrintWriter(standardOutput, true));

        assertThat(commandLine.execute("--help")).isEqualTo(0);
        assertThat(standardOutput.toString()).startsWith("Usage: ").contains("--port");
    }

    private BeanScope scopeWith(Map<String, String> environment) {
        RagSyncConfig config = new RagSyncConfig(environment(environment));
        scope = BeanScope.builder()
                .bean(RagSyncConfig.class, config)
                .bean(AgentConfig.class, config)
                .build();
        return scope;
    }

    private static HttpResponse<String> health(int port) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:%d/health".formatted(port))).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
