// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.UnauthorizedResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;
import org.quaia.core.JavalinAppFactory.HttpFailure;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static io.javalin.http.HttpStatus.CONFLICT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.logging.Level.SEVERE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.JavalinAppFactory.guarded;
import static org.quaia.core.JavalinAppFactory.requestBody;

class JavalinAppFactoryTest {
    private static final String PATH = "/probe";
    private static final String FAILURE_LOG = "Probing failed";
    private static final String FAILURE_DETAIL = "Internal Server Error";

    private Javalin runningApp;

    @AfterEach
    void tearDown() {
        if (runningApp != null) {
            runningApp.stop();
            runningApp = null;
        }
    }

    record Payload(String name, Instant at) {
    }

    record Named(String name) {
        Named {
            if (name == null) {
                throw new IllegalArgumentException("name is required");
            }
        }
    }

    record Keyed(String projectKey) {
        Keyed {
            if (projectKey == null) {
                throw new IllegalArgumentException("projectKey is required");
            }
        }
    }

    @Test
    void create_shouldSerializeRecordsWithJavaTimeThroughJackson() throws Exception {
        start(config -> config.routes.get(PATH, context ->
                context.json(new Payload("probe", Instant.parse("2026-10-02T10:15:30Z")))));

        HttpResponse<String> response = get();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"name\":\"probe\"").doesNotContain("\"at\":null");
    }

    @Nested
    class FailureAnswer {
        private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

        @BeforeEach
        void captureLogs() {
            logged.start();
            ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(JavalinAppFactory.class).addAppender(logged);
        }

        @AfterEach
        void detach() {
            ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(JavalinAppFactory.class).detachAppender(logged);
        }

        @Test
        void create_shouldAnswer500WithTheSharedDetail_andLogTheRequest_whenNoRouteAnswersAFailure() throws Exception {
            start(config -> config.routes.get(PATH, _ -> {
                throw new IllegalStateException("model missing");
            }));

            var response = get();

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.headers().firstValue("Content-Type")).get().asString().startsWith("application/json");
            assertThat(response.body()).isEqualTo("{\"detail\":\"Internal Server Error\"}");
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).isEqualTo("The request GET %s failed".formatted(PATH));
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("model missing");
            });
        }

        @Test
        void create_shouldAnswerTheDetailTheServerDerivesFromTheFailure() throws Exception {
            startWithDetail(config -> config.routes.get(PATH, _ -> {
                throw new IllegalArgumentException("no such scope");
            }));

            var response = get();

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).isEqualTo("{\"detail\":\"IllegalArgumentException: no such scope\"}");
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void create_shouldLogACancellationAtWarn_andStillAnswerIt(boolean byInterruption) throws Exception {
            start(config -> config.routes.get(PATH, _ -> {
                if (byInterruption) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted call");
                }
                throw new CancellationException("The work was cancelled.");
            }));

            var response = get();

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).isEqualTo("{\"detail\":\"Internal Server Error\"}");
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo("The request GET %s was cancelled".formatted(PATH));
            });
        }

        @Test
        void create_shouldOnlyLogAFailure_whenTheResponseIsAlreadyCommitted() throws Exception {
            start(config -> config.routes.get(PATH, context -> {
                context.res().getOutputStream().write("partial".getBytes(UTF_8));
                context.res().flushBuffer();
                throw new IllegalStateException("stream broken");
            }));

            var response = get();

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("partial");
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo("Suppressing a failure of an already committed response.");
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("stream broken");
            });
        }

        @Test
        void answerFailure_shouldOnlyLog_andTouchNothingElseOfTheContext_whenTheResponseIsRecycled() {
            var context = mock(Context.class);
            when(context.res()).thenThrow(new IllegalStateException("recycled response"));
            var failure = new IllegalStateException("late failure");

            JavalinAppFactory.answerFailure(failure, context, _ -> "unused");

            verify(context).res();
            verifyNoMoreInteractions(context);
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo("Suppressing a failure of an already committed response.");
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("late failure");
            });
        }

        @Test
        void create_shouldLeaveAnHttpResponseExceptionToJavalin_soThatItKeepsItsStatus() throws Exception {
            start(config -> config.routes.get(PATH, _ -> {
                throw new UnauthorizedResponse();
            }));

            var response = get();

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(logged.list).isEmpty();
        }

        @Test
        void create_shouldAnswerAnErrorWithTheDetailTheServerDerivesFromIt_andLogIt() throws Exception {
            startWithDetail(config -> config.routes.get(PATH, _ -> {
                throw new StackOverflowError("deep");
            }));

            var response = get();

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.headers().firstValue("Content-Type")).get().asString().startsWith("application/json");
            assertThat(response.body()).isEqualTo("{\"detail\":\"StackOverflowError: deep\"}");
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).isEqualTo("A request failed with an error");
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(StackOverflowError.class.getName());
            });
        }

        @Test
        void create_shouldOnlyLogAnError_whenTheResponseIsAlreadyCommitted() throws Exception {
            start(config -> config.routes.get(PATH, context -> {
                context.res().getOutputStream().write("partial".getBytes(UTF_8));
                context.res().flushBuffer();
                throw new LinkageError("late error");
            }));

            var response = get();

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("partial");
            assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly("A request failed with an error");
        }

        private void startWithDetail(Consumer<JavalinConfig> configure) {
            runningApp = JavalinAppFactory.create(failure -> "%s: %s".formatted(failure.getClass().getSimpleName(), failure.getMessage()),
                    configure).start("localhost", 0);
        }
    }

    @Test
    void create_shouldApplyCallerSettingsAfterSharedOnes() throws Exception {
        start(config -> {
            config.routes.get(PATH, _ -> {
                throw new IllegalStateException("caller handles it");
            });
            config.routes.exception(IllegalStateException.class, (exception, context) ->
                    context.status(409).result(exception.getMessage()));
        });

        HttpResponse<String> response = get();

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).isEqualTo("caller handles it");
    }

    @Test
    void create_shouldAnswerAnHttpFailureWithItsStatusAndDetail() throws Exception {
        start(config -> config.routes.get(PATH, _ -> {
            throw new HttpFailure(CONFLICT, "A sync of this scope is already running");
        }));

        HttpResponse<String> response = get();

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.headers().firstValue("Content-Type")).get().asString().startsWith("application/json");
        assertThat(response.body()).isEqualTo("{\"detail\":\"A sync of this scope is already running\"}");
    }

    @Test
    void requestBody_shouldReadTheCamelCaseBodyIntoTheRecord_andIgnoreTheSnakeCaseName() throws Exception {
        start(config -> config.routes.post(PATH, context -> context.result(requestBody(context, Keyed.class).projectKey())));

        HttpResponse<String> response = post("{\"projectKey\": \"PROJ\", \"project_key\": \"OLD\", \"other\": 1}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("PROJ");
    }

    @Test
    void requestBody_shouldAnswer422_whenTheBodyNamesTheFieldInSnakeCaseOnly() throws Exception {
        start(config -> config.routes.post(PATH, context -> context.result(requestBody(context, Keyed.class).projectKey())));

        HttpResponse<String> response = post("{\"project_key\": \"PROJ\"}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"projectKey is required\"}");
    }

    @Test
    void requestBody_shouldAnswer422WithTheRecordsReason_whenTheBodyDoesNotMatchTheRecord() throws Exception {
        start(config -> config.routes.post(PATH, context -> context.result(requestBody(context, Named.class).name())));

        HttpResponse<String> response = post("{}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"name is required\"}");
    }

    @Test
    void requestBody_shouldAnswer422_whenTheBodyIsNoJsonObject() throws Exception {
        start(config -> config.routes.post(PATH, context -> context.result(requestBody(context, Named.class).name())));

        HttpResponse<String> response = post("null");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).isEqualTo("{\"detail\":\"The body must be a JSON object\"}");
    }

    @Test
    void serveHealth_shouldAnswerOk() throws Exception {
        runningApp = JavalinAppFactory.create(JavalinAppFactory::serveHealth).start("localhost", 0);

        var response = send(HttpRequest.newBuilder(URI.create("http://localhost:%d/health".formatted(runningApp.port()))).GET().build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"ok\"}");
    }

    @Nested
    class Guarded {
        private static final String ROUTE_LOGGER = "org.quaia.core.probe.guarded";

        private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

        @BeforeEach
        void captureLogs() {
            logged.start();
            ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(ROUTE_LOGGER).addAppender(logged);
        }

        @AfterEach
        void detach() {
            ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(ROUTE_LOGGER).detachAppender(logged);
        }

        @Test
        void guarded_shouldLetTheRouteAnswer_whenItSucceeds() throws Exception {
            startGuarded(context -> context.result("done"));

            var response = post("{}");

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("done");
            assertThat(logged.list).isEmpty();
        }

        @Test
        void guarded_shouldLetAnHttpFailurePass_withoutLoggingIt() throws Exception {
            startGuarded(_ -> {
                throw new HttpFailure(CONFLICT, "busy");
            });

            var response = post("{}");

            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(response.body()).isEqualTo("{\"detail\":\"busy\"}");
            assertThat(logged.list).isEmpty();
        }

        @Test
        void guarded_shouldLetJavalinsAnswerToABodyOverTheLimitPass() throws Exception {
            runningApp = JavalinAppFactory.create(config -> {
                config.http.maxRequestSize = 4;
                config.routes.post(PATH, guarded(context -> context.result(requestBody(context, Named.class).name()),
                        LoggerFactory.getLogger(ROUTE_LOGGER), FAILURE_LOG));
            }).start("localhost", 0);

            var response = post("{\"name\": \"probe\"}");

            assertThat(response.statusCode()).isEqualTo(413);
            assertThat(response.body()).isEqualTo("Content Too Large");
            assertThat(logged.list).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void guarded_shouldAnswer500WithTheDetail_withoutAnErrorLine_whenTheRouteIsCancelled(boolean byInterruption) throws Exception {
            startGuarded(_ -> {
                if (byInterruption) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted call");
                }
                throw new CancellationException("The work was cancelled.");
            });

            var response = post("{}");

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).isEqualTo("{\"detail\":\"%s\"}".formatted(FAILURE_DETAIL));
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo("%s (the request was cancelled)".formatted(FAILURE_LOG));
            });
        }

        @Test
        void guarded_shouldLogAnyOtherFailureWithTheCallersLine_andAnswer500WithTheDetail() throws Exception {
            startGuarded(_ -> {
                throw new IllegalStateException("model missing");
            });

            var response = post("{}");

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).isEqualTo("{\"detail\":\"%s\"}".formatted(FAILURE_DETAIL));
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).isEqualTo(FAILURE_LOG);
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("model missing");
            });
        }

        @Test
        void guarded_shouldLogAnErrorWithTheCallersLine_andRethrowIt() throws Exception {
            Handler route = _ -> {
                throw new LinkageError("scripted error");
            };
            runningApp = JavalinAppFactory.create(_ -> "shared detail", config -> config.routes.post(PATH,
                    guarded(route, LoggerFactory.getLogger(ROUTE_LOGGER), FAILURE_LOG))).start("localhost", 0);

            var response = post("{}");

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).isEqualTo("{\"detail\":\"shared detail\"}");
            assertThat(logged.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).isEqualTo(FAILURE_LOG);
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(LinkageError.class.getName());
            });
        }

        private void startGuarded(Handler route) {
            start(config -> config.routes.post(PATH, guarded(route, LoggerFactory.getLogger(ROUTE_LOGGER), FAILURE_LOG)));
        }
    }

    @Test
    void httpFailure_shouldKeepItsStatusMessageAndCause() {
        var cause = new IllegalStateException("cause");

        var failure = new HttpFailure(CONFLICT, "conflict", cause);

        assertThat(failure.status()).isEqualTo(CONFLICT);
        assertThat(failure).hasMessage("conflict").hasCause(cause);
        assertThat(new HttpFailure(CONFLICT, "conflict")).hasNoCause();
    }

    @Test
    void create_shouldSendJavaUtilLoggingRecordsToSlf4j_insteadOfStandardError() {
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        var logbackLogger = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger("org.quaia.core.probe.library");
        logbackLogger.addAppender(captured);
        logbackLogger.setAdditive(false);
        try {
            JavalinAppFactory.create(_ -> {
            });

            Logger.getLogger("org.quaia.core.probe.library").warning("A library line");

            assertThat(captured.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).isEqualTo("A library line");
            });
            assertThat(Logger.getLogger("").getHandlers()).singleElement().isInstanceOf(SLF4JBridgeHandler.class);
        } finally {
            logbackLogger.setAdditive(true);
            logbackLogger.detachAppender(captured);
        }
    }

    @Test
    void create_shouldBridgeOncePerProcess_andKeepTheJavaUtilLoggingLevelsInStepWithLogback() {
        var logbackLogger = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger("org.quaia.core.probe.levels");
        try {
            JavalinAppFactory.create(_ -> {
            });
            JavalinAppFactory.create(_ -> {
            });

            logbackLogger.setLevel(Level.ERROR);

            assertThat(Logger.getLogger("org.quaia.core.probe.levels").getLevel()).isEqualTo(SEVERE);
            assertThat(Logger.getLogger("").getHandlers()).hasSize(1);
        } finally {
            logbackLogger.setLevel(null);
        }
    }

    private void start(Consumer<JavalinConfig> configure) {
        runningApp = JavalinAppFactory.create(configure).start("localhost", 0);
    }

    private HttpResponse<String> get() throws Exception {
        return send(HttpRequest.newBuilder(uri()).GET().build());
    }

    private HttpResponse<String> post(String body) throws Exception {
        return send(HttpRequest.newBuilder(uri()).POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private URI uri() {
        return URI.create("http://localhost:%d%s".formatted(runningApp.port(), PATH));
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
