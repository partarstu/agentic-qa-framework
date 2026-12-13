// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import io.javalin.config.JavalinConfig;
import io.javalin.http.ContentType;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.staticfiles.Location;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.agents.AgentDiscovery;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static io.javalin.http.Header.RETRY_AFTER;
import static io.javalin.http.HttpStatus.NOT_FOUND;
import static io.javalin.http.HttpStatus.TOO_MANY_REQUESTS;
import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static io.javalin.http.HttpStatus.UNPROCESSABLE_CONTENT;
import static java.util.Objects.requireNonNull;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.orchestrator.OrchestratorServer.RouteGroup.answer;

/**
 * The dashboard's routes: the login, the read routes and the manual discovery behind the bearer token, the two event streams behind the
 * stream token, and the UI's static files with the fallback to its index page for the UI's own paths.
 */
@Singleton
final class DashboardRoutes implements RouteGroup {
    private static final Logger LOG = LoggerFactory.getLogger(DashboardRoutes.class);
    private static final String DASHBOARD = "/api/dashboard";
    private static final String GLOBAL_STREAM = DASHBOARD + "/stream";
    private static final String AGENT_STREAM = DASHBOARD + "/agents/{agentId}/stream";
    private static final String TOKEN_EXPIRY = "dashboardStreamTokenExpiry";
    private static final int DEFAULT_TASK_LIMIT = 50;
    private static final int MAX_TASK_LIMIT = 100;
    private static final int DEFAULT_ERROR_LIMIT = 20;
    private static final int MAX_ERROR_LIMIT = 50;
    private static final int DEFAULT_LOG_LIMIT = 100;
    private static final String STATIC_DIRECTORY = "static";
    private static final String INDEX_PAGE = "index.html";
    private static final String UNKNOWN_API_PATH = "/api/*";
    private static final String ASSETS = "/assets";

    private final DashboardAuth auth;
    private final DashboardService service;
    private final DashboardStreams streams;
    private final AgentDiscovery discovery;
    private final Path staticRoot;

    private record LoginRequest(@NotNull String username, @NotNull String password) {
        LoginRequest {
            requireNonNull(username, "username is required");
            requireNonNull(password, "password is required");
        }

        @Override
        public @NotNull String toString() {
            return "LoginRequest[username=%s]".formatted(username);
        }
    }

    private record Verification(boolean valid, @NotNull String username) {
    }

    @Inject
    DashboardRoutes(@NotNull DashboardAuth auth, @NotNull DashboardService service, @NotNull DashboardStreams streams,
                    @NotNull AgentDiscovery discovery) {
        this(auth, service, streams, discovery, staticRootNextToTheJar());
    }

    DashboardRoutes(@NotNull DashboardAuth auth, @NotNull DashboardService service, @NotNull DashboardStreams streams,
                    @NotNull AgentDiscovery discovery, @NotNull Path staticRoot) {
        this.auth = auth;
        this.service = service;
        this.streams = streams;
        this.discovery = discovery;
        this.staticRoot = staticRoot;
    }

    @Override
    public void register(@NotNull JavalinConfig config) {
        var routes = config.routes;
        routes.post("/api/auth/login", this::login);
        routes.post("/api/auth/logout", context -> answer(context, Map.of("message", "Logged out successfully")));
        routes.get("/api/auth/verify", context -> answer(context, new Verification(true, auth.authenticatedUser(context))));
        routes.get(DASHBOARD + "/summary", authenticated(context -> answer(context, service.summary())));
        routes.get(DASHBOARD + "/agents", authenticated(context -> answer(context, service.agents())));
        routes.get(DASHBOARD + "/tasks", authenticated(context ->
                answer(context, service.recentTasks(limit(context, DEFAULT_TASK_LIMIT, MAX_TASK_LIMIT)))));
        routes.get(DASHBOARD + "/errors", authenticated(context ->
                answer(context, service.recentErrors(limit(context, DEFAULT_ERROR_LIMIT, MAX_ERROR_LIMIT)))));
        routes.get(DASHBOARD + "/rag-sync-status", authenticated(context -> answer(context, service.syncStatus())));
        routes.get(DASHBOARD + "/logs", authenticated(context -> answer(context, service.logs(
                wholeNumber(context, "limit", DEFAULT_LOG_LIMIT), wholeNumber(context, "offset", 0), context.queryParam("level"),
                context.queryParam("taskId"), context.queryParam("agentId")))));
        routes.post(DASHBOARD + "/discovery", authenticated(context -> answer(context, discovery.runManually())));
        routes.post(DASHBOARD + "/stream-token", authenticated(context -> answer(context, streams.mint())));
        routes.before(GLOBAL_STREAM, context -> context.attribute(TOKEN_EXPIRY, streams.tokenExpiryOf(context)));
        routes.before(AGENT_STREAM, context -> context.attribute(TOKEN_EXPIRY, streams.tokenExpiryOf(context)));
        routes.sse(GLOBAL_STREAM, client -> streams.streamGlobal(client, tokenExpiryOf(client.ctx())));
        routes.sse(AGENT_STREAM, client -> streams.streamAgent(client, client.ctx().pathParam("agentId"), tokenExpiryOf(client.ctx())));
        registerUi(config);
    }

    // The body is read before the attempt counts, so a malformed request never uses up an attempt.
    private void login(Context context) {
        var request = requestBody(context, LoginRequest.class);
        var wait = auth.loginWait(context);
        if (wait.isPresent()) {
            context.header(RETRY_AFTER, String.valueOf(wait.getAsLong()));
            throw new HttpFailure(TOO_MANY_REQUESTS, "Too many login attempts. Please wait before trying again.");
        }
        if (!auth.authenticate(request.username(), request.password())) {
            throw new HttpFailure(UNAUTHORIZED, "Invalid username or password");
        }
        answer(context, auth.createToken(request.username()));
    }

    // The token is checked before the query, so an unauthenticated request learns nothing about its parameters.
    private Handler authenticated(Handler handler) {
        return context -> {
            auth.authenticatedUser(context);
            handler.handle(context);
        };
    }

    private void registerUi(JavalinConfig config) {
        if (!Files.isDirectory(staticRoot)) {
            LOG.info("Dashboard UI static files not found. UI will not be available.");
            return;
        }
        config.staticFiles.add(files -> {
            files.hostedPath = "/";
            files.directory = staticRoot.toString();
            files.location = Location.EXTERNAL;
        });
        // Registered after every API route, which Javalin matches in registration order, so it answers only an unknown API path.
        config.routes.get(UNKNOWN_API_PATH, _ -> {
            throw new HttpFailure(NOT_FOUND, "API endpoint not found");
        });
        var indexPage = staticRoot.resolve(INDEX_PAGE);
        config.spaRoot.addHandler("/", context -> serveUiPath(context, indexPage));
    }

    // Reached only for a GET that accepts HTML and matched no route and no file of the static root.
    private static void serveUiPath(Context context, Path indexPage) throws IOException {
        var path = context.path();
        if (path.equals(ASSETS) || path.startsWith(ASSETS + "/")) {
            throw new HttpFailure(NOT_FOUND, "Not Found");
        }
        context.contentType(ContentType.HTML).result(Files.newInputStream(indexPage));
    }

    private static Instant tokenExpiryOf(Context context) {
        return requireNonNull(context.attribute(TOKEN_EXPIRY), "The stream token was not checked");
    }

    private static int limit(Context context, int defaultLimit, int maxLimit) {
        int limit = wholeNumber(context, "limit", defaultLimit);
        if (limit > maxLimit) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, "limit must be at most %d".formatted(maxLimit));
        }
        return limit;
    }

    private static int wholeNumber(Context context, String name, int defaultValue) {
        var value = context.queryParam(name);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, "%s must be a whole number".formatted(name), e);
        }
    }

    private static Path staticRootNextToTheJar() {
        try {
            var codeLocation = Path.of(DashboardRoutes.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return codeLocation.resolveSibling(STATIC_DIRECTORY);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("The orchestrator's code location is no file path", e);
        }
    }
}
