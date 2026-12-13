// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;

import java.time.Instant;

import static io.javalin.http.HttpStatus.NOT_FOUND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ErrorRecorderTest {
    private final ErrorHistory history = new ErrorHistory(mock(DashboardStateStore.class));
    private final ErrorRecorder recorder = new ErrorRecorder(history);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ErrorRecorder.class);

    @BeforeEach
    void captureLogs() {
        logged.start();
        logger.addAppender(logged);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logged);
    }

    @Test
    void record_shouldLogTheErrorWithItsCause_andAddItToTheHistory() {
        var cause = new IllegalStateException("agent unreachable");
        var before = Instant.now();

        recorder.record("Initial agent discovery failed: agent unreachable", "task-1", "agent-1", cause);

        var event = logged.list.getFirst();
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        assertThat(event.getFormattedMessage()).isEqualTo("Initial agent discovery failed: agent unreachable");
        assertThat(event.getThrowableProxy().getMessage()).isEqualTo("agent unreachable");
        var error = history.all().getFirst();
        assertThat(error.errorId()).isNotBlank();
        assertThat(error.timestamp()).isBetween(before, Instant.now());
        assertThat(error.message()).isEqualTo("Initial agent discovery failed: agent unreachable");
        assertThat(error.taskId()).isEqualTo("task-1");
        assertThat(error.agentId()).isEqualTo("agent-1");
        assertThat(error.tracebackSnippet()).contains("IllegalStateException: agent unreachable");
    }

    @Test
    void record_shouldKeepTheFirst500CharactersOfTheStackTrace_countingCharactersOutsideTheBasicPlane() {
        var emoji = new String(Character.toChars(0x1F600));
        var cause = new IllegalStateException(emoji.repeat(600));
        cause.setStackTrace(new StackTraceElement[0]);
        var head = "java.lang.IllegalStateException: ";

        recorder.record("failed", null, null, cause);

        var snippet = history.all().getFirst().tracebackSnippet();
        assertThat(snippet).isEqualTo("%s%s".formatted(head, emoji.repeat(500 - head.length())));
    }

    @Test
    void record_shouldKeepAShortStackTraceWhole() {
        var cause = new IllegalStateException("short");
        cause.setStackTrace(new StackTraceElement[0]);

        recorder.record("failed", null, null, cause);

        assertThat(history.all().getFirst().tracebackSnippet()).isEqualTo("java.lang.IllegalStateException: short%n".formatted());
    }

    @Test
    void record_shouldLeaveTheSnippetOut_andTheIdsUnset_whenNoneAreGiven() {
        recorder.record("failed without a cause", null, null, null);

        var error = history.all().getFirst();
        assertThat(error.tracebackSnippet()).isNull();
        assertThat(error.taskId()).isNull();
        assertThat(error.agentId()).isNull();
        assertThat(logged.list.getFirst().getThrowableProxy()).isNull();
    }

    @Test
    void record_shouldGiveEveryErrorItsOwnId() {
        recorder.record("first", null, null, null);
        recorder.record("second", null, null, null);

        assertThat(history.all()).extracting(ErrorRecord::errorId).doesNotHaveDuplicates();
    }

    @Test
    void fail_shouldRecordTheError_andReturnTheFailureWithItsStatusAndMessage() {
        var cause = new IllegalArgumentException("no agent");

        var failure = recorder.fail(NOT_FOUND, "Orchestrator has currently no registered agents.", "task-2", null, cause);

        assertThat(failure.status()).isEqualTo(NOT_FOUND);
        assertThat(failure.getMessage()).isEqualTo("Orchestrator has currently no registered agents.");
        assertThat(failure.getCause()).isSameAs(cause);
        assertThat(history.all()).singleElement().satisfies(error -> {
            assertThat(error.message()).isEqualTo("Orchestrator has currently no registered agents.");
            assertThat(error.taskId()).isEqualTo("task-2");
        });
        assertThat(logged.list).extracting(ILoggingEvent::getLevel).containsExactly(Level.ERROR);
    }
}
