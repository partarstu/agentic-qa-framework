// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.jul.LevelChangePropagator;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.http.ContentType;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpResponseException;
import io.javalin.http.HttpStatus;
import io.javalin.json.JavalinJackson;
import jakarta.servlet.http.HttpServletResponse;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static io.javalin.http.HttpStatus.UNPROCESSABLE_CONTENT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.quaia.core.utils.CommonUtils.isCancellation;
import static org.quaia.core.utils.JsonMappers.fromRequestBody;
import static org.quaia.core.utils.JsonMappers.toJson;

/**
 * Creates the Javalin instances of the agent servers and services with the settings they all share, among them the answer to an
 * {@link HttpFailure} and to every other failure that no route answered.
 */
public final class JavalinAppFactory {
    /** The body size a server accepts when its callers send long untrusted texts (task inputs, documents) instead of Javalin's 1 MB. */
    public static final long TEXT_REQUEST_MAX_BYTES = 10_000_000;
    /** The detail of the answer to a failure that no route answered, unless the server derives it from the failure. */
    public static final String INTERNAL_ERROR_DETAIL = "Internal Server Error";
    private static final Logger LOG = LoggerFactory.getLogger(JavalinAppFactory.class);
    private static final String HEALTH_PATH = "/health";

    private JavalinAppFactory() {
    }

    /** Applies the shared settings first, then the caller's routes and settings; the instance is not started. */
    public static @NotNull Javalin create(@NotNull Consumer<JavalinConfig> configure) {
        return create(_ -> INTERNAL_ERROR_DETAIL, configure);
    }

    /**
     * Applies the shared settings first, answering a failure that no route answered with status 500 and the detail the function
     * gives for it, then the caller's routes and settings; the instance is not started.
     */
    public static @NotNull Javalin create(@NotNull Function<Throwable, String> failureDetail, @NotNull Consumer<JavalinConfig> configure) {
        bridgeJavaUtilLogging();
        return Javalin.create(config -> {
            config.jsonMapper(new JavalinJackson());
            config.routes.exception(HttpFailure.class, (failure, context) ->
                    context.status(failure.status()).json(new ErrorBody(failure.getMessage())));
            config.routes.exception(Exception.class, (failure, context) -> answerFailure(failure, context, failureDetail));
            config.router.javaLangErrorHandler((response, error) -> answerError(error, response, failureDetail));
            configure.accept(config);
        });
    }

    // A committed response, an SSE stream above all, cannot take an answer any more; a recycled one throws on every access, even
    // on reading its request, so it is left untouched, or Javalin's own handling of that new failure recurses without end.
    static void answerFailure(@NotNull Exception failure, @NotNull Context context, @NotNull Function<Throwable, String> failureDetail) {
        if (isCommitted(context)) {
            LOG.warn("Suppressing a failure of an already committed response.", failure);
            return;
        }
        if (isCancellation(failure)) {
            LOG.warn("The request {} {} was cancelled", context.method(), context.path());
        } else {
            LOG.error("The request {} {} failed", context.method(), context.path(), failure);
        }
        context.status(INTERNAL_SERVER_ERROR).json(new ErrorBody(failureDetail.apply(failure)));
    }

    private static boolean isCommitted(Context context) {
        try {
            return context.res().isCommitted();
        } catch (IllegalStateException _) {
            return true;
        }
    }

    // Javalin hands an Error only the servlet response, whose status it has already set to 500.
    private static void answerError(Error error, HttpServletResponse response, Function<Throwable, String> failureDetail) {
        LOG.error("A request failed with an error", error);
        try {
            if (response.isCommitted()) {
                return;
            }
            response.setContentType(ContentType.APPLICATION_JSON.getMimeType());
            response.getOutputStream().write(toJson(new ErrorBody(failureDetail.apply(error))).getBytes(UTF_8));
        } catch (IOException | IllegalStateException failure) {
            LOG.warn("Could not answer the failed request.", failure);
        }
    }

    /**
     * Sends the {@code java.util.logging} records of the server's libraries to its SLF4J logging instead of standard error, once
     * per process, and keeps their levels in step with the levels logback is configured with.
     */
    static synchronized void bridgeJavaUtilLogging() {
        if (SLF4JBridgeHandler.isInstalled()) {
            return;
        }
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            var levelPropagator = new LevelChangePropagator();
            levelPropagator.setContext(context);
            levelPropagator.setResetJUL(true);
            levelPropagator.start();
            context.addListener(levelPropagator);
        }
        SLF4JBridgeHandler.removeHandlersForRootLogger();
        SLF4JBridgeHandler.install();
    }

    /** Answers the liveness check {@code GET /health} with {@code {"status": "ok"}}, without a credential and without any other work. */
    public static void serveHealth(@NotNull JavalinConfig config) {
        config.routes.get(HEALTH_PATH, context -> context.json(Map.of("status", "ok")));
    }

    /**
     * Wraps a route so that each of its own failures is logged on the caller's logger and answered with status 500 and the shared detail
     * (an {@link Error} is rethrown), never left to the shared failure answer, while an {@link HttpFailure} and Javalin's own answers
     * pass unchanged.
     */
    public static @NotNull Handler guarded(@NotNull Handler route, @NotNull Logger log, @NotNull String failureLog) {
        return context -> {
            try {
                route.handle(context);
            } catch (HttpFailure | HttpResponseException answered) {
                throw answered;
            } catch (RuntimeException failure) {
                if (failure instanceof CancellationException || Thread.currentThread().isInterrupted()) {
                    log.warn("{} (the request was cancelled)", failureLog);
                } else {
                    log.error(failureLog, failure);
                }
                throw new HttpFailure(INTERNAL_SERVER_ERROR, INTERNAL_ERROR_DETAIL, failure);
            } catch (Error error) {
                log.error(failureLog, error);
                throw error;
            }
        };
    }

    /**
     * Reads the request's camelCase JSON body into the record before any work is done.
     *
     * @throws HttpFailure with status 422 and the reason when the body is malformed or does not match the record
     */
    public static <T> @NotNull T requestBody(@NotNull Context context, @NotNull Class<T> type) {
        try {
            return fromRequestBody(context.body(), type);
        } catch (IllegalArgumentException e) {
            throw new HttpFailure(UNPROCESSABLE_CONTENT, e.getMessage(), e);
        }
    }

    /**
     * The JSON body of every refused or failed request, {@code {"detail": <reason>}}, whose reason is a text or, where a server passes
     * another service's answer on, that answer.
     */
    public record ErrorBody(@Nullable Object detail) {
        /** The name of the field that holds the reason. */
        public static final String DETAIL_FIELD = "detail";
    }

    /** A refused or failed request, which every server answers with its status and the {@link ErrorBody} of its message. */
    public static final class HttpFailure extends RuntimeException {
        private final HttpStatus status;

        public HttpFailure(@NotNull HttpStatus status, @NotNull String message) {
            this(status, message, null);
        }

        public HttpFailure(@NotNull HttpStatus status, @NotNull String message, @Nullable Throwable cause) {
            super(message, cause);
            this.status = status;
        }

        public @NotNull HttpStatus status() {
            return status;
        }
    }
}
