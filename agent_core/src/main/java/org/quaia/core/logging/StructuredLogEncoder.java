// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import net.logstash.logback.composite.loggingevent.LoggingEventFormattedTimestampJsonProvider;
import net.logstash.logback.composite.loggingevent.StackTraceJsonProvider;
import net.logstash.logback.encoder.LoggingEventCompositeJsonEncoder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.security.SecretRedactingThrowableConverter;
import org.quaia.core.utils.JsonMappers;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_ID;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_NAME;
import static org.quaia.core.logging.StructuredLogFieldsProvider.LEVEL;
import static org.quaia.core.logging.StructuredLogFieldsProvider.LOGGER;
import static org.quaia.core.logging.StructuredLogFieldsProvider.MESSAGE;

/**
 * Writes every log event as one JSON object with the field names the QuAIA services log under: a UTC {@code timestamp} with
 * microseconds and offset, the fields of {@link StructuredLogFieldsProvider}, and the redacted stack trace as {@code exception}.
 */
public class StructuredLogEncoder extends LoggingEventCompositeJsonEncoder {
    public static final String TIMESTAMP = "timestamp";
    public static final String EXCEPTION = "exception";
    private static final String TIMESTAMP_PATTERN = "yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx";

    @Override
    public void start() {
        var timestamp = new LoggingEventFormattedTimestampJsonProvider();
        timestamp.setFieldName(TIMESTAMP);
        timestamp.setPattern(TIMESTAMP_PATTERN);
        timestamp.setTimeZone("UTC");

        var throwableConverter = new SecretRedactingThrowableConverter();
        throwableConverter.setContext(getContext());
        var exception = new StackTraceJsonProvider();
        exception.setFieldName(EXCEPTION);
        exception.setThrowableConverter(throwableConverter);

        var providers = getProviders();
        providers.addProvider(timestamp);
        providers.addProvider(new StructuredLogFieldsProvider());
        providers.addProvider(exception);
        providers.setContext(getContext());
        super.start();
    }

    /**
     * A log line in the JSON form {@link StructuredLogEncoder} writes, read back with its fields; a field that is absent or
     * {@code null} in the line is {@code null} here.
     */
    public record StructuredLogLine(@Nullable String timestamp, @Nullable String level, @Nullable String logger, @NotNull String message,
                                    @Nullable String exception, @Nullable String agentId, @Nullable String agentName) {
        private static final ObjectReader JSON_READER = JsonMappers.PLAIN.reader().with(FAIL_ON_TRAILING_TOKENS);
        private static final Pattern LINE_BREAKS = Pattern.compile("\\r\\n|[\\n\\x0B\\f\\r\\x1C-\\x1E\\x85\\u2028\\u2029]");

        /** Reads a line that is one JSON object with a {@code message} field; any other line is no structured log line. */
        public static @NotNull Optional<StructuredLogLine> parse(@NotNull String line) {
            JsonNode record;
            try {
                record = JSON_READER.readTree(line);
            } catch (JsonProcessingException _) {
                return Optional.empty();
            }
            if (record == null || !record.isObject() || !record.has(MESSAGE)) {
                return Optional.empty();
            }
            return Optional.of(new StructuredLogLine(text(record, TIMESTAMP), text(record, LEVEL), text(record, LOGGER),
                    requireNonNullElse(text(record, MESSAGE), ""), text(record, EXCEPTION), text(record, AGENT_ID),
                    text(record, AGENT_NAME)));
        }

        /** Renders a structured log line as {@code <timestamp> - <logger> - <level> - <message>} and returns any other line unchanged. */
        public static @NotNull String renderLine(@NotNull String line) {
            return parse(line).map(StructuredLogLine::render).orElse(line);
        }

        /**
         * Renders every line of a log text, as {@link #lines(String)} splits it, as {@link #renderLine(String)} does, joined by line feeds.
         */
        public static @NotNull String renderText(@NotNull String text) {
            return lines(text).stream().map(StructuredLogLine::renderLine).collect(joining("\n"));
        }

        /**
         * The lines of a text, each ending at any line or paragraph separator, the text's last line break ending its last line; an empty
         * text has none.
         */
        public static @NotNull List<String> lines(@NotNull String text) {
            if (text.isEmpty()) {
                return List.of();
            }
            var lines = LINE_BREAKS.split(text, -1);
            var lineCount = lines[lines.length - 1].isEmpty() ? lines.length - 1 : lines.length;
            return List.of(lines).subList(0, lineCount);
        }

        /** The message, followed on a new line by the exception text when the line has one. */
        public @NotNull String messageWithException() {
            return exception == null || exception.isEmpty() ? message : "%s\n%s".formatted(message, exception);
        }

        public @NotNull String render() {
            return "%s - %s - %s - %s".formatted(requireNonNullElse(timestamp, ""), requireNonNullElse(logger, ""),
                    requireNonNullElse(level, ""), messageWithException());
        }

        private static @Nullable String text(@NotNull JsonNode record, @NotNull String field) {
            var value = record.get(field);
            if (value == null || value.isNull()) {
                return null;
            }
            return value.isTextual() ? value.textValue() : value.toString();
        }
    }
}
