// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Context;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import io.avaje.inject.External;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.config.scopes.BaseAgentRequestScope;
import org.quaia.core.logging.StructuredLogEncoder;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;
import static org.quaia.core.logging.StructuredLogFieldsProvider.TASK_ID;

/**
 * Captures the log events of a running task and hands each one to a sink on the logging thread while the task runs. Thread-safe.
 */
@BaseAgentRequestScope
public class LogCapture implements AutoCloseable {
    // A task captures only the application's own loggers, so framework and third-party lines (which may carry credentials or
    // request/response bodies) never enter the client-facing stream.
    private static final String APP_LOGGER_NAME = "org.quaia";

    private final Logger capturedLogger;
    private final Consumer<ILoggingEvent> eventSink;
    private final List<String> keptLines;
    private final @Nullable StructuredLogEncoder encoder;
    private EventForwardingAppender appender;

    /** Keeps the structured line of every event of the application's own loggers for the report and streams it through the emitter. */
    @Inject
    public LogCapture(@External @NotNull StreamingEventEmitter eventEmitter) {
        var appLogger = appLogger();
        var encoder = startedEncoder(appLogger.getLoggerContext());
        var lines = Collections.synchronizedList(new ArrayList<String>());
        this(appLogger, event -> {
            var line = lineOf(encoder, event);
            lines.add(line);
            eventEmitter.emitLog(line);
        }, lines, encoder);
    }

    private LogCapture(Logger capturedLogger, Consumer<ILoggingEvent> eventSink, List<String> keptLines,
                       @Nullable StructuredLogEncoder encoder) {
        this.capturedLogger = capturedLogger;
        this.eventSink = eventSink;
        this.keptLines = keptLines;
        this.encoder = encoder;
    }

    /**
     * Hands the structured line of every event of the application's own loggers that belongs to the task, or to no task, to the sink, on
     * the logging thread, and keeps no lines for a report; the sink must only buffer the line.
     */
    public static @NotNull LogCapture structured(@NotNull String taskId, @NotNull Consumer<String> lineSink) {
        var appLogger = appLogger();
        var encoder = startedEncoder(appLogger.getLoggerContext());
        return new LogCapture(appLogger, event -> {
            var eventTaskId = event.getMDCPropertyMap().get(TASK_ID);
            if (eventTaskId == null || eventTaskId.equals(taskId)) {
                lineSink.accept(lineOf(encoder, event));
            }
        }, List.of(), encoder);
    }

    /** Hands every event that reaches the root logger to the sink, on the logging thread; the sink must only buffer what it takes. */
    public static @NotNull LogCapture events(@NotNull Consumer<ILoggingEvent> eventSink) {
        var rootLogger = (Logger) LoggerFactory.getLogger(ROOT_LOGGER_NAME);
        return new LogCapture(rootLogger, eventSink, List.of(), null);
    }

    public void start() {
        appender = new EventForwardingAppender(eventSink);
        appender.setContext(capturedLogger.getLoggerContext());
        appender.setName("log-capture-streaming");
        appender.start();
        capturedLogger.addAppender(appender);
    }

    /** Detaches the capture; every captured line has reached its sink when it returns. */
    @PreDestroy
    public void stop() {
        if (appender != null) {
            capturedLogger.detachAppender(appender);
            appender.stop();
        }
        // The encoder's per-thread JSON writers reference the encoder itself, so until it is stopped they keep it, with its buffers,
        // in the thread-local map of every long-lived thread that logged during the task.
        if (encoder != null) {
            encoder.stop();
        }
    }

    @Nullable StructuredLogEncoder encoder() {
        return encoder;
    }

    @Override
    public void close() {
        stop();
    }

    /** The structured lines of the events captured so far, in their order; none for a capture that keeps no lines. */
    public @NotNull List<String> getLogs() {
        synchronized (keptLines) {
            return List.copyOf(keptLines);
        }
    }

    private static Logger appLogger() {
        return (Logger) LoggerFactory.getLogger(APP_LOGGER_NAME);
    }

    private static StructuredLogEncoder startedEncoder(Context context) {
        var encoder = new StructuredLogEncoder();
        encoder.setContext(context);
        encoder.start();
        return encoder;
    }

    // Logback computes an event's caller data from the stack of the thread that reads it, so a line is encoded on the logging thread.
    private static String lineOf(StructuredLogEncoder encoder, ILoggingEvent event) {
        return new String(encoder.encode(event), UTF_8).stripTrailing();
    }

    /**
     * Hands every event to its sink on the logging thread, where the event's caller data is still the logging code's; an event logged
     * while a sink handles another one is left out, so a sink that logs never recurses.
     */
    private static final class EventForwardingAppender extends UnsynchronizedAppenderBase<ILoggingEvent> {
        private static final ScopedValue<Boolean> FORWARDING = ScopedValue.newInstance();
        private final Consumer<ILoggingEvent> eventSink;

        private EventForwardingAppender(Consumer<ILoggingEvent> eventSink) {
            this.eventSink = eventSink;
        }

        @Override
        protected void append(ILoggingEvent event) {
            if (FORWARDING.isBound()) {
                return;
            }
            ScopedValue.where(FORWARDING, true).run(() -> eventSink.accept(event));
        }
    }
}
