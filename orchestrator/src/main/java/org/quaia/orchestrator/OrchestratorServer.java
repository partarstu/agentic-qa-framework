// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import io.javalin.Javalin;
import org.quaia.core.AbstractServer;
import io.javalin.config.JavalinConfig;
import io.javalin.http.ContentType;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AbstractServer.SourceOffer;
import org.quaia.core.InboundCredentialCheck;
import org.quaia.core.InboundCredentialCheck.Refusal;
import org.quaia.core.InboundCredentialCheck.Settings;
import org.quaia.core.JavalinAppFactory;
import org.quaia.orchestrator.dashboard.DashboardAuth;
import org.quaia.orchestrator.dashboard.DashboardStateMaintenance;
import org.quaia.orchestrator.dashboard.StreamingHub;

import java.util.List;

import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static org.quaia.core.InboundCredentialCheck.API_KEY_HEADER;
import static org.quaia.core.utils.JsonMappers.toJson;

/** The orchestrator's main class: it serves the route groups of every subsystem behind the shared failure answers. */
@Singleton
public final class OrchestratorServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OrchestratorServer.class);
    private static final List<String> WORKFLOW_PATHS = List.of("/new-requirements-available", "/story-ready-for-test-case-generation",
            "/update-test-case-db", "/update-jira-db", "/update-sharepoint-db", "/update-confluence-db", "/execute-tests", "/execute-test");
    private static final String SOURCE_PATH = "/api/source";
    private static final String SERVICE_NAME = "QuAIA";

    private final OrchestratorConfig config;
    private final DashboardAuth dashboardAuth;
    private final List<RouteGroup> routeGroups;
    private final DashboardStateMaintenance dashboardState;
    private final StreamingHub streamingHub;
    private final List<BackgroundLoop> backgroundLoops;
    // Set once by start(); close() runs on the JVM's shutdown hook thread.
    private volatile @Nullable Javalin app;

    @Inject
    OrchestratorServer(@NotNull OrchestratorConfig config, @NotNull DashboardAuth dashboardAuth, @NotNull List<RouteGroup> routeGroups,
                       @NotNull DashboardStateMaintenance dashboardState, @NotNull StreamingHub streamingHub,
                       @NotNull List<BackgroundLoop> backgroundLoops) {
        this.config = config;
        this.dashboardAuth = dashboardAuth;
        this.routeGroups = List.copyOf(routeGroups);
        this.dashboardState = dashboardState;
        this.streamingHub = streamingHub;
        this.backgroundLoops = List.copyOf(backgroundLoops);
    }

    static void main() {
        AbstractServer.launch().get(OrchestratorServer.class).start();
    }

    /**
     * Checks the dashboard's login configuration, restores the dashboard's persisted state and starts the background loops, then serves
     * on the configured bind address.
     *
     * @throws IllegalStateException when the dashboard's login is not configured securely, before anything starts
     */
    public @NotNull Javalin start() {
        dashboardAuth.validateConfiguration();
        dashboardState.start();
        LOG.info("Orchestrator starting up...");
        backgroundLoops.forEach(BackgroundLoop::start);
        var started = JavalinAppFactory.create(this::configure).start(config.getHost(), config.getStartPort());
        app = started;
        return started;
    }

    @Override
    public void close() {
        LOG.info("Orchestrator shutting down.");
        var started = app;
        if (started != null) {
            started.stop();
        }
        streamingHub.shutdown();
    }

    private void configure(JavalinConfig javalin) {
        var apiKeyCheck = new InboundCredentialCheck(new Settings(API_KEY_HEADER, "", config.getOrchestratorApiKey().orElse(null),
                new Refusal(SERVICE_UNAVAILABLE, "Server authentication is not configured.",
                        "ORCHESTRATOR_API_KEY is not configured; rejecting request to protected endpoint."),
                new Refusal(UNAUTHORIZED, "Unauthorized: Invalid API Key")));
        WORKFLOW_PATHS.forEach(path -> javalin.routes.before(path, apiKeyCheck));
        var sourceOffer = SourceOffer.of(SERVICE_NAME, config.getSourceUrl()
                .orElseThrow(() -> new IllegalStateException("The source URL (source.url / SOURCE_URL) must be configured")));
        javalin.routes.get(SOURCE_PATH, context -> context.json(sourceOffer));
        routeGroups.forEach(group -> group.register(javalin));
    }

    /** Work the orchestrator runs in the background while it serves: started by the server before it accepts requests, stopped on close. */
    public interface BackgroundLoop extends AutoCloseable {
        void start();

        @Override
        void close();
    }

    /** The routes of one subsystem, which the orchestrator's server registers at its start. */
    public interface RouteGroup {

        void register(@NotNull JavalinConfig config);

        /** Answers with the body as camelCase JSON. */
        static void answer(@NotNull Context context, @NotNull Object body) {
            context.contentType(ContentType.APPLICATION_JSON).result(toJson(body));
        }
    }
}
