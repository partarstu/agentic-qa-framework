// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import io.avaje.inject.BeanScope;
import org.quaia.core.AbstractServer;
import io.javalin.Javalin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.rag.sync.RagSyncRoutes;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** The local sync service, which runs a requested sync inline for development; the cloud runs the job's runner instead. */
@Command(name = "local_service", description = "Run the local RAG sync service.")
public final class RagSyncServer implements Runnable {
    @Option(names = "--port", description = "The port to listen on; defaults to PORT, else 8080.")
    private @Nullable Integer port;
    @Option(names = {"-h", "--help"}, usageHelp = true, description = "Show this help message and exit.")
    private boolean isHelpRequested;

    static void main(String[] args) {
        int exitCode = new CommandLine(new RagSyncServer()).execute(args);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    @Override
    public void run() {
        start(AbstractServer.launch(), port);
    }

    /** Starts the routes of the scope on every interface the configured host names, on the port, else the configured one. */
    static @NotNull Javalin start(@NotNull BeanScope scope, @Nullable Integer port) {
        var config = scope.get(RagSyncConfig.class);
        return scope.get(RagSyncRoutes.class).start(config.getHost(), port != null ? port : config.getStartPort());
    }
}
