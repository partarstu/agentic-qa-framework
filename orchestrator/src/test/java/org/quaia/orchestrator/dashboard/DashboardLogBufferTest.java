// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.quaia.core.security.SecretRegistry;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.AgentLogParser;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class DashboardLogBufferTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = LoggerFactory.getLogger(DashboardLogBufferTest.class);
    private static final String MARKER = "dashboard-log-buffer-test";

    private final DashboardStateStore stateStore = mock(DashboardStateStore.class);
    private final DashboardLogBuffer buffer = new DashboardLogBuffer(stateStore);

    record ReferencePage(int limit, int offset, @Nullable String level, List<String> messages) {
    }

    @AfterEach
    void detach() {
        buffer.close();
        MDC.clear();
    }

    @Test
    void capture_shouldKeepEveryLineThatReachesTheRootLogger_withTheTaskContextOfTheMdc() {
        buffer.start();
        var before = Instant.now();
        MDC.put("taskId", "task-1");
        MDC.put("agentId", "agent-1");
        MDC.put("agentName", "Agent 1");

        LOG.warn("{} routing {}", MARKER, "KAN-1");

        var entry = ownLines().getFirst();
        assertThat(entry.level()).isEqualTo("WARNING");
        assertThat(entry.logger()).isEqualTo(DashboardLogBufferTest.class.getName());
        assertThat(entry.message()).isEqualTo("%s routing KAN-1".formatted(MARKER));
        assertThat(entry.taskId()).isEqualTo("task-1");
        assertThat(entry.agentId()).isEqualTo("agent-1");
        assertThat(entry.agentName()).isEqualTo("Agent 1");
        assertThat(Instant.parse(entry.timestamp())).isBetween(before.minusMillis(1), Instant.now());
        assertThat(entry.timestamp()).endsWith("+00:00");
    }

    @Test
    void capture_shouldPersistEachLineAsALogRecordWithoutAnId() {
        buffer.start();

        LOG.info("{} persisted", MARKER);

        var entry = ownLines().getFirst();
        verify(stateStore).enqueue(eq(RecordKind.LOG), isNull(), eq(entry));
    }

    @Test
    void capture_shouldLeaveOutTheLinesOfTheHttpLibraries() {
        buffer.start();

        for (var noisyLogger : List.of("org.eclipse.jetty.server.Server", "io.javalin.Javalin", "java.net.http.HttpClient",
                "org.apache.hc.client5.http.impl.classic.InternalHttpClient")) {
            LoggerFactory.getLogger(noisyLogger).error("{} noise", MARKER);
        }
        LOG.error("{} kept", MARKER);

        assertThat(ownLines()).extracting(LogEntry::message).containsExactly("%s kept".formatted(MARKER));
    }

    @Test
    void capture_shouldRedactASecretInTheMessage_asTheStructuredLogDoes() {
        SecretRegistry.global().reset(Pattern.compile("(?i).*secret.*"));
        try {
            SecretRegistry.global().register("DASHBOARD_JWT_SECRET", "jwt-s3cr3t-of-the-buffer-test");
            buffer.start();

            LOG.info("{} token jwt-s3cr3t-of-the-buffer-test", MARKER);

            assertThat(ownLines().getFirst().message()).doesNotContain("jwt-s3cr3t-of-the-buffer-test");
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }
    }

    @Test
    void capture_shouldStop_whenTheBufferIsClosed() {
        buffer.start();
        buffer.close();

        LOG.info("{} after close", MARKER);

        assertThat(ownLines()).isEmpty();
    }

    @Test
    void ids_shouldBeDistinct_andShareThePrefixOfThisProcess() {
        buffer.start();

        LOG.info("{} one", MARKER);
        LOG.info("{} two", MARKER);

        var ids = ownLines().stream().map(LogEntry::id).toList();
        assertThat(ids).doesNotHaveDuplicates().hasSize(2);
        assertThat(ids).allMatch(id -> id.matches("[0-9a-f]{12}:\\d+"));
        assertThat(ids.get(0).split(":")[0]).isEqualTo(ids.get(1).split(":")[0]);
        assertThat(new DashboardLogBuffer(stateStore).nextId().split(":")[0]).isNotEqualTo(ids.getFirst().split(":")[0]);
    }

    @Test
    void capacity_shouldDropTheOldestLine_whenTheBufferIsFull() {
        var smallBuffer = new DashboardLogBuffer(stateStore, 2);

        smallBuffer.restore(List.of(entry("00:00:01", "INFO", "one"), entry("00:00:02", "INFO", "two"),
                entry("00:00:03", "INFO", "three")));

        assertThat(smallBuffer.page(10, 0, null)).extracting(LogEntry::message).containsExactly("three", "two");
    }

    @ParameterizedTest
    @MethodSource("referencePages")
    void page_shouldSliceTheLinesAsTheReference(ReferencePage reference) {
        var levels = List.of("INFO", "WARNING", "INFO", "ERROR", "INFO", "WARNING", "DEBUG");
        buffer.restore(IntStream.range(0, levels.size()).mapToObj(index -> entry("00:00:0%d".formatted(index), levels.get(index),
                "line %d".formatted(index))).toList());

        assertThat(buffer.page(reference.limit(), reference.offset(), reference.level())).extracting(LogEntry::message)
                .isEqualTo(reference.messages());
    }

    @Test
    void restore_shouldKeepTheNewestLinesInChronologicalOrder() {
        var smallBuffer = new DashboardLogBuffer(stateStore, 2);
        smallBuffer.restore(List.of(entry("00:00:03", "INFO", "boot line")));

        smallBuffer.restore(List.of(entry("00:00:01", "INFO", "oldest"), entry("00:00:02", "INFO", "older")));

        assertThat(smallBuffer.page(10, 0, null)).extracting(LogEntry::message).containsExactly("boot line", "older");
    }

    @Test
    void restore_shouldKeepAPersistedCopyOfALineThisProcessHolds_asASecondLine() {
        var line = entry("00:00:01", "INFO", "written before a retried restore");
        buffer.restore(List.of(line));

        buffer.restore(List.of(line));

        assertThat(buffer.page(10, 0, null)).containsExactly(line, line);
    }

    private List<LogEntry> ownLines() {
        return buffer.page(Integer.MAX_VALUE, 0, null).stream().filter(entry -> entry.message().startsWith(MARKER)).toList().reversed();
    }

    private static LogEntry entry(String time, String level, String message) {
        return new LogEntry("p:%s".formatted(message), "2026-01-01T%s+00:00".formatted(time), level, "orchestrator", message, null, null,
                null);
    }

    static List<ReferencePage> referencePages() {
        try (var json = DashboardLogBufferTest.class.getResourceAsStream("log_page_reference.json")) {
            return JSON.readValue(json, new TypeReference<>() {
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Nested
    class AgentLogParserTests {

        @Test
        void numbering_shouldCountTheNonEmptyLinesOfTheTask() {
            var entries = AgentLogParser.parse(List.of("first\n\nsecond", "   ", "third"), "task-1", "agent-1", 0);

            assertThat(entries).extracting(LogEntry::id).containsExactly("task-1:1", "task-1:2", "task-1:3");
        }

        @Test
        void numbering_shouldGiveAStreamedBatchTheIdsAPageOfTheWholeLogGives() {
            var firstBatch = List.of("2026-01-01 12:00:00 - agent - INFO - one", "", "21:10:43.758 INFO Ui - two");
            var secondBatch = List.of("three", "four");
            var streamedIds = new ArrayList<String>();

            streamedIds.addAll(AgentLogParser.parse(firstBatch, "t1", "agent-1", 0).stream().map(LogEntry::id).toList());
            streamedIds.addAll(AgentLogParser.parse(secondBatch, "t1", "agent-1", streamedIds.size()).stream().map(LogEntry::id).toList());
            var wholeLog = new ArrayList<>(firstBatch);
            wholeLog.addAll(secondBatch);

            assertThat(streamedIds).containsExactly("t1:1", "t1:2", "t1:3", "t1:4");
            assertThat(AgentLogParser.parse(wholeLog, "t1", "agent-1", 0)).extracting(LogEntry::id).isEqualTo(streamedIds);
        }

        @Test
        void structuredLine_shouldKeepItsFields_withTheOrchestratorsTaskId() {
            var line = """
                    {"timestamp": "2026-05-04T10:33:56+00:00", "level": "ERROR", "message": "Failed", "logger": "ui_agent", \
                    "taskId": "remote-task", "agentId": null, "agentName": "UI Agent", "exception": "Traceback: boom"}""";

            var entry = AgentLogParser.parse(List.of(line), "task-1", "agent-1", 0).getFirst();

            assertThat(entry).isEqualTo(new LogEntry("task-1:1", "2026-05-04T10:33:56+00:00", "ERROR", "ui_agent",
                    "Failed\nTraceback: boom", "task-1", "agent-1", "UI Agent"));
        }

        @Test
        void structuredLine_shouldReadANullField_asAnAbsentOne() {
            var line = """
                    {"timestamp": null, "level": null, "logger": null, "message": "Started", "agentId": null, "agentName": null}""";

            var entry = AgentLogParser.parse(List.of(line), "task-1", "agent-1", 0).getFirst();

            assertThat(entry).isEqualTo(new LogEntry("task-1:1", "", "INFO", "agent.agent-1", "Started", "task-1", "agent-1", null));
        }

        @Test
        void plainLine_shouldBeAnInfoLineOfTheAgentWithTheWholeLineAsItsMessage() {
            var line = "2026-01-06 12:00:00,123 - agent - WARNING - one";

            var entry = AgentLogParser.parse(List.of(line), "task-1", "agent-1", 0).getFirst();

            assertThat(entry).isEqualTo(new LogEntry("task-1:1", "", "INFO", "agent.agent-1", line, "task-1", "agent-1", null));
        }

        @Test
        void lines_shouldBreakAtEveryLineAndRecordSeparator_andTakeALineOfNonBreakingSpacesForText() {
            var entries = AgentLogParser.parse(List.of("a\u00a0\nb\u001cc\u2028d\u001e", "\u00a0"), "task-1", "agent-1", 0);

            assertThat(entries).extracting(LogEntry::message).containsExactly("a\u00a0", "b", "c", "d", "\u00a0");
        }
    }
}
