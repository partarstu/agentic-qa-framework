// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.core.JsonGenerator;
import net.logstash.logback.composite.AbstractJsonProvider;
import org.quaia.core.security.SecretRegistry;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Writes the fields of a structured log line besides its timestamp and exception: the level under its Cloud Logging name, the
 * redacted message, the source location, and the task context the agent keeps in the MDC, with any other MDC entry under
 * {@code custom}.
 */
public class StructuredLogFieldsProvider extends AbstractJsonProvider<ILoggingEvent> {
    public static final String LEVEL = "level";
    public static final String MESSAGE = "message";
    public static final String LOGGER = "logger";
    public static final String AGENT_NAME = "agentName";
    public static final String TASK_ID = "taskId";
    public static final String AGENT_ID = "agentId";
    private static final List<String> CONTEXT_FIELDS = List.of(AGENT_NAME, TASK_ID, AGENT_ID);
    private static final String CUSTOM_FIELD = "custom";
    private static final String JAVA_SOURCE_SUFFIX = ".java";

    private final CloudLoggingSeverityConverter severityConverter = new CloudLoggingSeverityConverter();

    @Override
    public void writeTo(JsonGenerator generator, ILoggingEvent event) throws IOException {
        var severity = severityConverter.convert(event);
        generator.writeStringField(LEVEL, severity);
        generator.writeStringField("severity", severity);
        generator.writeStringField(MESSAGE, SecretRegistry.global().redact(Objects.requireNonNullElse(event.getFormattedMessage(), "")));
        generator.writeStringField(LOGGER, event.getLoggerName());
        writeSourceLocation(generator, event);
        writeContext(generator, event.getMDCPropertyMap());
    }

    private static void writeSourceLocation(JsonGenerator generator, ILoggingEvent event) throws IOException {
        var callerData = event.getCallerData();
        if (callerData == null || callerData.length == 0) {
            generator.writeNullField("module");
            generator.writeNullField("line");
            return;
        }
        var caller = callerData[0];
        generator.writeStringField("module", moduleName(caller.getFileName()));
        generator.writeNumberField("line", caller.getLineNumber());
    }

    private static String moduleName(String fileName) {
        if (fileName == null) {
            return null;
        }
        return fileName.endsWith(JAVA_SOURCE_SUFFIX) ? fileName.substring(0, fileName.length() - JAVA_SOURCE_SUFFIX.length()) : fileName;
    }

    private static void writeContext(JsonGenerator generator, Map<String, String> mdc) throws IOException {
        for (var field : CONTEXT_FIELDS) {
            generator.writeStringField(field, mdc.get(field));
        }
        var custom = mdc.entrySet().stream().filter(entry -> !CONTEXT_FIELDS.contains(entry.getKey())).toList();
        if (custom.isEmpty()) {
            return;
        }
        generator.writeObjectFieldStart(CUSTOM_FIELD);
        for (var entry : custom) {
            generator.writeStringField(entry.getKey(), entry.getValue());
        }
        generator.writeEndObject();
    }
}
