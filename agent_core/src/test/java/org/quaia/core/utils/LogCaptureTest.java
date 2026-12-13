// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.logging.StructuredLogEncoder.StructuredLogLine;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class LogCaptureTest {

    private LogCapture logCapture;
    private static final Logger LOG = LoggerFactory.getLogger(LogCaptureTest.class);
    private static final int GC_ATTEMPTS = 50;

    @BeforeEach
    void setUp() {
        logCapture = new LogCapture(StreamingEventEmitter.NOOP);
    }

    @AfterEach
    void tearDown() {
        logCapture.stop();
    }

    @Test
    void capture_shouldStreamEachLogLineLiveInOrderAndFlushOnStop() {
        StreamingEventEmitter eventEmitter = mock(StreamingEventEmitter.class);
        LogCapture streamingCapture = new LogCapture(eventEmitter);
        streamingCapture.start();
        try {
            LOG.info("Streamed log message 1");
            LOG.info("Streamed log message 2");
            LOG.info("Streamed log message 3");
        } finally {
            streamingCapture.stop();
        }

        // stop() drains the queue before returning, so by now every line must have been emitted, in logging order.
        InOrder inOrder = inOrder(eventEmitter);
        inOrder.verify(eventEmitter).emitLog(contains("Streamed log message 1"));
        inOrder.verify(eventEmitter).emitLog(contains("Streamed log message 2"));
        inOrder.verify(eventEmitter).emitLog(contains("Streamed log message 3"));
    }

    @Test
    void capture_shouldLeaveOutTheLinesTheSinkLogs_withoutRecursing() {
        StreamingEventEmitter eventEmitter = mock(StreamingEventEmitter.class);
        doAnswer(_ -> {
            LOG.info("Logged while streaming a line");
            return null;
        }).when(eventEmitter).emitLog(anyString());
        LogCapture streamingCapture = new LogCapture(eventEmitter);
        streamingCapture.start();
        try {
            LOG.info("The task's own line");
        } finally {
            streamingCapture.stop();
        }

        verify(eventEmitter).emitLog(contains("The task's own line"));
        verify(eventEmitter, never()).emitLog(contains("Logged while streaming a line"));
        assertThat(streamingCapture.getLogs()).singleElement().asString().contains("The task's own line");
    }

    @Test
    void capture_shouldNotCaptureOrStreamLogsOutsideAppLogger() {
        StreamingEventEmitter eventEmitter = mock(StreamingEventEmitter.class);
        LogCapture appLoggerCapture = new LogCapture(eventEmitter);
        appLoggerCapture.start();
        Logger externalLogger = LoggerFactory.getLogger("com.external.ThirdPartyLibrary");
        try {
            externalLogger.info("Sensitive third-party message");
        } finally {
            appLoggerCapture.stop();
        }

        assertThat(appLoggerCapture.getLogs()).noneMatch(line -> line.contains("Sensitive third-party message"));
        verify(eventEmitter, never()).emitLog(contains("Sensitive third-party message"));
    }

    @Test
    void getLogs_shouldReturnEmptyListWhenNotStarted() {
        assertThat(logCapture.getLogs()).isEmpty();
    }

    @Test
    void getLogs_shouldReturnTheStructuredLineOfEveryCapturedEvent_withItsTaskContext() throws Exception {
        logCapture.start();
        MDC.put("agentName", "UI Test Execution Agent");
        MDC.put("taskId", "task-3");
        try {
            LOG.info("Test log message");
            LOG.error("Error message with {}", "param", new IllegalStateException("Element not found"));
        } finally {
            MDC.clear();
        }

        var mapper = new ObjectMapper();
        var lines = logCapture.getLogs().stream().map(line -> readTree(mapper, line)).toList();
        assertThat(lines).extracting(line -> line.get("level").asText(), line -> line.get("message").asText())
                .containsExactly(tuple("INFO", "Test log message"), tuple("ERROR", "Error message with param"));
        assertThat(lines).allSatisfy(line -> {
            assertThat(line.get("logger").asText()).isEqualTo(LogCaptureTest.class.getName());
            assertThat(line.get("module").asText()).isEqualTo("LogCaptureTest");
            assertThat(line.get("agentName").asText()).isEqualTo("UI Test Execution Agent");
            assertThat(line.get("taskId").asText()).isEqualTo("task-3");
        });
        assertThat(lines.getLast().get("exception").asText()).contains("IllegalStateException: Element not found");
        assertThat(logCapture.getLogs()).noneMatch(line -> line.contains("\n"));
    }

    @Test
    void capture_shouldStreamTheStructuredLinesItKeepsForTheReport() {
        var streamed = new CopyOnWriteArrayList<String>();
        StreamingEventEmitter eventEmitter = mock(StreamingEventEmitter.class);
        doAnswer(invocation -> streamed.add(invocation.getArgument(0))).when(eventEmitter).emitLog(anyString());
        var capture = new LogCapture(eventEmitter);
        capture.start();
        try {
            LOG.info("First streamed line");
            LOG.warn("Second streamed line");
        } finally {
            capture.stop();
        }

        assertThat(streamed).isEqualTo(capture.getLogs()).hasSize(2)
                .allSatisfy(line -> assertThat(StructuredLogLine.parse(line)).isPresent());
    }

    @Test
    void stop_shouldStopCapturing() {
        logCapture.start();
        LOG.info("First message");
        logCapture.stop();
        LOG.info("Second message");

        List<String> logs = logCapture.getLogs();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0)).contains("First message");
        assertThat(logs.get(0)).doesNotContain("Second message");
    }

    @Test
    void getLogs_shouldNotThrowWhenAppendedConcurrently() throws InterruptedException {
        logCapture.start();
        var stop = new AtomicBoolean(false);
        var failure = new AtomicReference<Throwable>();

        var messages = 500;
        Thread writer = new Thread(() -> {
            for (int i = 0; i < messages; i++) {
                LOG.info("Concurrent message {}", i);
            }
        });
        Thread reader = new Thread(() -> {
            try {
                while (!stop.get()) {
                    logCapture.getLogs();
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        reader.start();
        writer.start();
        writer.join();
        stop.set(true);
        reader.join();

        assertThat(failure.get()).isNull();
        assertThat(logCapture.getLogs()).filteredOn(line -> line.contains("Concurrent message")).hasSize(messages);
    }

    @Test
    void structured_shouldForwardEachLineAsJsonWithTheTaskContextOfTheMdc() throws Exception {
        var lines = new CopyOnWriteArrayList<String>();
        try (var capture = LogCapture.structured("task-7", lines::add)) {
            capture.start();
            MDC.put("agentName", "Incident Creation Agent");
            MDC.put("taskId", "task-7");
            try {
                LOG.info("Structured message {}", 1);
            } finally {
                MDC.clear();
            }
        }

        assertThat(lines).hasSize(1);
        var line = new ObjectMapper().readTree(lines.getFirst());
        assertThat(line.get("message").asText()).isEqualTo("Structured message 1");
        assertThat(line.get("level").asText()).isEqualTo("INFO");
        assertThat(line.get("logger").asText()).isEqualTo(LogCaptureTest.class.getName());
        assertThat(line.get("module").asText()).isEqualTo("LogCaptureTest");
        assertThat(line.get("agentName").asText()).isEqualTo("Incident Creation Agent");
        assertThat(line.get("taskId").asText()).isEqualTo("task-7");
        assertThat(lines.getFirst()).doesNotContain("\n");
    }

    @Test
    void structured_shouldForwardTheLinesOfItsOwnTaskAndOfNoTask_butNoneOfAnotherTask() throws Exception {
        var lines = new CopyOnWriteArrayList<String>();
        try (var capture = LogCapture.structured("task-7", lines::add)) {
            capture.start();
            LOG.info("Line of no task");
            logInTask("task-7", "Line of the own task");
            var otherTask = Thread.ofVirtual().start(() -> logInTask("task-8", "Line of another task"));
            otherTask.join();
        }

        assertThat(lines).hasSize(2);
        assertThat(lines.getFirst()).contains("Line of no task");
        assertThat(lines.getLast()).contains("Line of the own task");
    }

    @Test
    void stop_shouldLetTheEncoderBeCollected_whenALongLivedThreadLoggedThroughIt() throws InterruptedException {
        var capture = LogCapture.structured("task-7", _ -> {
        });
        capture.start();
        LOG.info("A line encoded on this thread");
        capture.stop();
        LOG.info("A later line, which lets the logger drop its cached copy of the detached appender");
        var encoder = new WeakReference<>(capture.encoder());
        capture = null;

        for (var attempt = 0; attempt < GC_ATTEMPTS && encoder.get() != null; attempt++) {
            System.gc();
            Thread.sleep(10);
        }

        assertThat(encoder.get()).isNull();
    }

    @Test
    void structured_shouldForwardNoLineOfALoggerOutsideTheApplication() {
        var lines = new CopyOnWriteArrayList<String>();
        try (var capture = LogCapture.structured("task-7", lines::add)) {
            capture.start();
            LoggerFactory.getLogger("com.external.ThirdPartyLibrary").warn("Library warning");
            LOG.info("Application line");
        }

        assertThat(lines).singleElement().asString().contains("Application line");
    }

    @Test
    void events_shouldHandEveryEventThatReachesTheRootLoggerToTheSink_onTheLoggingThread_untilStopped() {
        var events = new CopyOnWriteArrayList<ILoggingEvent>();
        var threads = new CopyOnWriteArrayList<Thread>();
        try (var capture = LogCapture.events(event -> {
            events.add(event);
            threads.add(Thread.currentThread());
        })) {
            capture.start();
            LoggerFactory.getLogger("com.external.ThirdPartyLibrary").warn("Library warning {}", 7);
        }
        LOG.info("After the capture stopped");

        assertThat(events).filteredOn(event -> event.getLoggerName().equals("com.external.ThirdPartyLibrary"))
                .singleElement().satisfies(event -> assertThat(event.getFormattedMessage()).isEqualTo("Library warning 7"));
        assertThat(events).noneMatch(event -> event.getFormattedMessage().equals("After the capture stopped"));
        assertThat(threads).containsOnly(Thread.currentThread());
    }

    @Test
    void structured_shouldKeepNoEventsForAReport() {
        try (var capture = LogCapture.structured("task-7", _ -> {
        })) {
            capture.start();
            LOG.info("Not kept");

            assertThat(capture.getLogs()).isEmpty();
        }
    }

    private static void logInTask(String taskId, String message) {
        MDC.put("taskId", taskId);
        try {
            LOG.info(message);
        } finally {
            MDC.remove("taskId");
        }
    }

    private static JsonNode readTree(ObjectMapper mapper, String line) {
        try {
            return mapper.readTree(line);
        } catch (JsonProcessingException e) {
            throw new AssertionError("Not a JSON line: %s".formatted(line), e);
        }
    }
}
