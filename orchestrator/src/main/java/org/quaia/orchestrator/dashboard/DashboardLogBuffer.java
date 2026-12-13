// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import ch.qos.logback.classic.spi.ILoggingEvent;
import io.avaje.inject.PostConstruct;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Collection;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.logging.CloudLoggingSeverityConverter;
import org.quaia.core.logging.StructuredLogEncoder.StructuredLogLine;
import org.quaia.core.security.SecretRegistry;
import org.quaia.core.utils.LogCapture;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_ID;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_NAME;
import static org.quaia.core.logging.StructuredLogFieldsProvider.TASK_ID;
import static org.quaia.core.utils.IsoTimestamps.isoUtc;

/**
 * The orchestrator's own log lines that the dashboard shows, the newest kept and each one persisted, without the high-volume lines of the
 * HTTP libraries; safe for concurrent use.
 */
@Singleton
public final class DashboardLogBuffer implements AutoCloseable {
    static final int MAX_SIZE = 50_000;
    private static final List<String> NOISE_LOGGER_PREFIXES = List.of("org.eclipse.jetty", "io.javalin", "java.net.http", "org.apache.hc");
    private static final int PROCESS_PREFIX_LENGTH = 12;

    private final DashboardStateStore stateStore;
    private final int maxSize;
    private final LogCapture capture = LogCapture.events(this::record);
    private final CloudLoggingSeverityConverter levels = new CloudLoggingSeverityConverter();
    // Its own per process, so that the line numbers of a restarted orchestrator never repeat a persisted id.
    private final String processPrefix = UUID.randomUUID().toString().replace("-", "").substring(0, PROCESS_PREFIX_LENGTH);
    private final AtomicLong lineNumbers = new AtomicLong();
    private final Deque<LogEntry> entries = new ArrayDeque<>();

    @Inject
    DashboardLogBuffer(@NotNull DashboardStateStore stateStore) {
        this(stateStore, MAX_SIZE);
    }

    DashboardLogBuffer(@NotNull DashboardStateStore stateStore, int maxSize) {
        this.stateStore = stateStore;
        this.maxSize = maxSize;
    }

    /** Starts taking every log line that reaches the root logger. */
    @PostConstruct
    void start() {
        capture.start();
    }

    @Override
    public void close() {
        capture.close();
    }

    /** The id of a new orchestrator log line, distinct from every id of this and of earlier processes. */
    @NotNull String nextId() {
        return "%s:%d".formatted(processPrefix, lineNumbers.incrementAndGet());
    }

    /** The lines of the level, all for none, paged as {@link #newestFirstPage} pages them. */
    public synchronized @NotNull List<LogEntry> page(int limit, int offset, @Nullable String level) {
        var matching = level == null || level.isEmpty() ? List.copyOf(entries) : withLevel(level.toUpperCase(Locale.ROOT));
        return newestFirstPage(matching, limit, offset);
    }

    /**
     * The chronological lines newest first: {@code limit} of them after skipping the {@code offset} newest, counted as a slice of the
     * chronological lines, so that a negative offset reaches past the newest line and a limit below 1 gives none.
     */
    static @NotNull List<LogEntry> newestFirstPage(@NotNull List<LogEntry> chronological, int limit, int offset) {
        long total = chronological.size();
        if (offset >= total) {
            return List.of();
        }
        long end = total - offset;
        long start = Math.max(0, end - limit);
        if (start >= Math.min(end, total)) {
            return List.of();
        }
        return List.copyOf(chronological.subList((int) start, (int) Math.min(end, total)).reversed());
    }

    /** Merges persisted lines with the lines of this process by their time, keeping the newest; nothing is persisted again. */
    synchronized void restore(@NotNull List<LogEntry> persisted) {
        var merged = new ArrayList<>(persisted);
        merged.addAll(entries);
        merged.sort(comparing(LogEntry::timestamp));
        entries.clear();
        entries.addAll(merged.subList(Math.max(0, merged.size() - maxSize), merged.size()));
    }

    private List<LogEntry> withLevel(String level) {
        return entries.stream().filter(entry -> entry.level().equals(level)).toList();
    }

    private void record(ILoggingEvent event) {
        var loggerName = event.getLoggerName();
        if (NOISE_LOGGER_PREFIXES.stream().anyMatch(loggerName::startsWith)) {
            return;
        }
        var context = event.getMDCPropertyMap();
        var message = SecretRegistry.global().redact(requireNonNullElse(event.getFormattedMessage(), ""));
        var entry = new LogEntry(nextId(), isoUtc(event.getInstant()), levels.convert(event), loggerName, message, context.get(TASK_ID),
                context.get(AGENT_ID), context.get(AGENT_NAME));
        synchronized (this) {
            entries.addLast(entry);
            if (entries.size() > maxSize) {
                entries.removeFirst();
            }
        }
        stateStore.enqueue(RecordKind.LOG, null, entry);
    }

    /**
     * A log line as the dashboard lists, streams and stores it, the orchestrator's own or an agent's.
     *
     * @param id        the line's id, which every page of the same log repeats
     * @param timestamp the time as the line gave it, empty when it gave none
     */
    public record LogEntry(@NotNull String id, @NotNull String timestamp, @NotNull String level, @NotNull String logger,
                           @NotNull String message, @Nullable String taskId, @Nullable String agentId, @Nullable String agentName) {
        public LogEntry {
            requireNonNull(id, "id");
            requireNonNull(timestamp, "timestamp");
            requireNonNull(level, "level");
            requireNonNull(logger, "logger");
            requireNonNull(message, "message");
        }
    }

    /**
     * Turns the log chunks an agent streams or returns into the dashboard's log lines: a structured JSON line with its fields, and any
     * other line as its own message at INFO.
     */
    public static final class AgentLogParser {
        private static final String DEFAULT_LEVEL = "INFO";
        private static final String AGENT_LOGGER = "agent.%s";

        private AgentLogParser() {
        }

        /**
         * The entries of the non-empty lines of the chunks, whose ids {@code <task id>:<n>} count the task's non-empty lines after the ones
         * already parsed, so that a streamed batch and a later page of the whole log give a line the same id.
         *
         * @param taskId             the orchestrator's id of the task, which every entry carries
         * @param precedingLineCount the non-empty lines of the task parsed before these chunks
         */
        public static @NotNull List<LogEntry> parse(@NotNull Collection<String> chunks, @NotNull String taskId, @NotNull String agentId,
                                                    int precedingLineCount) {
            var entries = new ArrayList<LogEntry>();
            for (var chunk : chunks) {
                for (var line : StructuredLogLine.lines(chunk)) {
                    if (!line.isBlank()) {
                        var id = "%s:%d".formatted(taskId, precedingLineCount + entries.size() + 1);
                        entries.add(parseLine(line, id, taskId, agentId));
                    }
                }
            }
            return List.copyOf(entries);
        }

        private static LogEntry parseLine(String line, String id, String taskId, String agentId) {
            var structured = StructuredLogLine.parse(line);
            if (structured.isEmpty()) {
                return new LogEntry(id, "", DEFAULT_LEVEL, AGENT_LOGGER.formatted(agentId), line, taskId, agentId, null);
            }
            var fields = structured.get();
            var lineAgentId = fields.agentId();
            return new LogEntry(id, requireNonNullElse(fields.timestamp(), ""), requireNonNullElse(fields.level(), DEFAULT_LEVEL),
                    requireNonNullElse(fields.logger(), AGENT_LOGGER.formatted(agentId)), fields.messageWithException(), taskId,
                    lineAgentId == null || lineAgentId.isEmpty() ? agentId : lineAgentId, fields.agentName());
        }
    }
}
