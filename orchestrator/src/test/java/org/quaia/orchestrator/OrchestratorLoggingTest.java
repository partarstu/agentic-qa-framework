// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.quaia.core.logging.StructuredLogEncoder;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;

class OrchestratorLoggingTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @AfterEach
    void clearLogContext() {
        MDC.clear();
    }

    @Test
    void taskAndAgentIdsInTheLine_ofTheModulesStructuredStdoutLines() throws Exception {
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        var stdout = (OutputStreamAppender<ILoggingEvent>) context.getLogger(ROOT_LOGGER_NAME).getAppender("STDOUT");
        var logger = (Logger) LoggerFactory.getLogger(OrchestratorServer.class);
        MDC.put("taskId", "task-1");
        MDC.put("agentId", "agent-1");
        var event = new LoggingEvent(Logger.FQCN, logger, Level.INFO, "Sent task {} to agent {}", null, new Object[]{"task-1", "agent-1"});

        var line = JSON.readTree(new String(stdout.getEncoder().encode(event), UTF_8));

        assertThat(stdout.getEncoder()).isInstanceOf(StructuredLogEncoder.class);
        assertThat(line.path("message").asText()).isEqualTo("Sent task task-1 to agent agent-1");
        assertThat(line.path("taskId").asText()).isEqualTo("task-1");
        assertThat(line.path("agentId").asText()).isEqualTo("agent-1");
        assertThat(line.path("logger").asText()).isEqualTo(OrchestratorServer.class.getName());
        assertThat(line.path("severity").asText()).isEqualTo("INFO");
        assertThat(logger.isInfoEnabled()).isTrue();
    }
}
