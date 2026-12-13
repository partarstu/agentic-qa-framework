// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy;
import ch.qos.logback.core.util.FileSize;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;

class StructuredLoggingConfigurationTest {
    private static final String LOG_TO_FILE = "LOG_TO_FILE";
    private final LoggerContext context = new LoggerContext();

    @TempDir
    private Path logDir;

    @AfterEach
    void stopContext() {
        context.stop();
    }

    @Test
    void configuration_shouldWriteJsonLinesToTheRotatedServiceLogFile_withTheAgentAtInfoAndLibrariesAtWarnByDefault() throws Exception {
        configure(Map.of("LOG_DIR", logDir.toString()));

        context.getLogger("org.quaia.SomeComponent").info("Agent started");

        var root = context.getLogger(ROOT_LOGGER_NAME);
        assertThat(root.getLevel()).isEqualTo(Level.WARN);
        assertThat(context.getLogger("org.quaia").getLevel()).isEqualTo(Level.INFO);
        assertThat(context.getLogger("io.a2a").getEffectiveLevel()).isEqualTo(Level.WARN);
        assertThat(root.getAppender("STDOUT")).isNotNull();
        var file = (RollingFileAppender<?>) root.getAppender("FILE");
        assertThat(Path.of(file.getFile())).isEqualTo(logDir.resolve("incident_creation.log"));
        var rolling = (FixedWindowRollingPolicy) file.getRollingPolicy();
        assertThat(rolling.getMinIndex()).isEqualTo(1);
        assertThat(rolling.getMaxIndex()).isEqualTo(5);
        assertThat(((SizeBasedTriggeringPolicy<?>) file.getTriggeringPolicy()).getMaxFileSize()).isEqualTo(FileSize.valueOf("10MB"));
        var line = new ObjectMapper().readTree(Files.readAllLines(logDir.resolve("incident_creation.log"), UTF_8).getFirst());
        assertThat(line.get("message").asText()).isEqualTo("Agent started");
        assertThat(line.get("severity").asText()).isEqualTo("INFO");
        assertThat(line.get("logger").asText()).isEqualTo("org.quaia.SomeComponent");
        assertThat(line.get("module").asText()).isEqualTo("StructuredLoggingConfigurationTest");
    }

    @Test
    void configuration_shouldWriteNoFile_whenLogToFileIsOff() throws Exception {
        configure(Map.of("LOG_DIR", logDir.toString(), "LOG_TO_FILE", "False"));

        assertThat(context.getLogger(ROOT_LOGGER_NAME).getAppender("FILE")).isNull();
        assertThat(context.getLogger(ROOT_LOGGER_NAME).getAppender("STDOUT")).isNotNull();
    }

    @Test
    void configuration_shouldLogOnlyToStdout_whenCloudLoggingIsEnabled() throws Exception {
        configure(Map.of("LOG_DIR", logDir.toString(), "GOOGLE_CLOUD_LOGGING_ENABLED", "true"));

        assertThat(context.getLogger(ROOT_LOGGER_NAME).getAppender("FILE")).isNull();
        assertThat(context.getLogger(ROOT_LOGGER_NAME).getAppender("STDOUT")).isNotNull();
    }

    @Test
    void configuration_shouldTakeTheAgentsLogLevelUnderItsQuaiaName() throws Exception {
        configure(Map.of("LOG_DIR", logDir.toString(), "LOG_LEVEL", "warning"));

        assertThat(context.getLogger("org.quaia").getLevel()).isEqualTo(Level.WARN);
    }

    @Test
    void configuration_shouldApply_whenTheAgentConfigurationIsTheFirstClassToLog() throws Exception {
        // A class loader of its own initialises logback once more, from the logger of AgentConfig, as the agent does at its start.
        System.setProperty(LOG_TO_FILE, "false");
        try (var loader = new URLClassLoader(classPathUrls(), ClassLoader.getPlatformClassLoader())) {
            Class.forName("org.quaia.core.AgentConfig", true, loader);

            var loggerContext = Class.forName("org.slf4j.LoggerFactory", true, loader).getMethod("getILoggerFactory").invoke(null);
            var rootLogger = loggerContext.getClass().getMethod("getLogger", String.class).invoke(loggerContext, ROOT_LOGGER_NAME);
            var stdout = rootLogger.getClass().getMethod("getAppender", String.class).invoke(rootLogger, "STDOUT");
            assertThat(stdout).as("the appender of the structured configuration").isNotNull();
        } finally {
            System.clearProperty(LOG_TO_FILE);
        }
    }

    private static URL[] classPathUrls() throws MalformedURLException {
        var entries = System.getProperty("java.class.path").split(File.pathSeparator);
        var urls = new URL[entries.length];
        for (int index = 0; index < entries.length; index++) {
            urls[index] = Path.of(entries[index]).toUri().toURL();
        }
        return urls;
    }

    private void configure(Map<String, String> properties) throws Exception {
        context.setMDCAdapter(new LogbackMDCAdapter());
        properties.forEach(context::putProperty);
        var configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(StructuredLoggingConfigurationTest.class.getClassLoader().getResource("logback.xml"));
    }
}
