// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.logging.StructuredLogEncoder.StructuredLogLine;
import org.quaia.core.security.SecretRegistry;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class StructuredLogEncoderTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final StackTraceElement CALLER = new StackTraceElement("org.quaia.agents.IncidentTools", "createIssue",
            "IncidentTools.java", 42);

    private final LoggerContext context = new LoggerContext();
    private final StructuredLogEncoder encoder = new StructuredLogEncoder();

    @BeforeEach
    void startEncoder() {
        encoder.setContext(context);
        encoder.start();
    }

    @AfterEach
    void resetSecrets() {
        SecretRegistry.global().reset(Pattern.compile("(?!)"));
    }

    @Test
    void encode_shouldWriteOneJsonObjectWithTheFieldsOfTheQuaiaLogLines() throws Exception {
        var event = event(Level.INFO, "Created incident {}", null, Map.of("agentName", "Incident Creation Agent", "taskId", "task-1"));

        var line = encode(event);

        assertThat(line.get("timestamp").asText()).isEqualTo("2026-11-13T21:05:07.123456+00:00");
        assertThat(line.get("level").asText()).isEqualTo("INFO");
        assertThat(line.get("severity").asText()).isEqualTo("INFO");
        assertThat(line.get("message").asText()).isEqualTo("Created incident PROJ-7");
        assertThat(line.get("logger").asText()).isEqualTo("org.quaia.agents.IncidentTools");
        assertThat(line.get("module").asText()).isEqualTo("IncidentTools");
        assertThat(line.get("line").asInt()).isEqualTo(42);
        assertThat(line.get("agentName").asText()).isEqualTo("Incident Creation Agent");
        assertThat(line.get("taskId").asText()).isEqualTo("task-1");
        assertThat(line.has("agentId")).isTrue();
        assertThat(line.get("agentId").isNull()).isTrue();
        assertThat(line.has("exception")).isFalse();
        assertThat(line.has("custom")).isFalse();
    }

    @Test
    void encode_shouldWriteNullContextFields_whenTheEventHasNoTaskContext() throws Exception {
        var line = encode(event(Level.INFO, "Server started", null, Map.of()));

        assertThat(line.get("agentName").isNull()).isTrue();
        assertThat(line.get("taskId").isNull()).isTrue();
        assertThat(line.get("agentId").isNull()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"TRACE, DEBUG", "DEBUG, DEBUG", "INFO, INFO", "WARN, WARNING", "ERROR, ERROR"})
    void encode_shouldWriteTheLevelUnderTheNamesOfTheQuaiaServices(String level, String expected) throws Exception {
        var line = encode(event(Level.toLevel(level), "message", null, Map.of()));

        assertThat(line.get("level").asText()).isEqualTo(expected);
        assertThat(line.get("severity").asText()).isEqualTo(expected);
    }

    @Test
    void encode_shouldWriteOtherMdcEntriesUnderCustom() throws Exception {
        var line = encode(event(Level.INFO, "message", null, Map.of("taskId", "task-1", "attempt", "2")));

        assertThat(line.get("custom").get("attempt").asText()).isEqualTo("2");
        assertThat(line.get("custom").has("taskId")).isFalse();
    }

    @Test
    void encode_shouldWriteTheStackTraceAsException_whenTheEventCarriesOne() throws Exception {
        var line = encode(event(Level.ERROR, "Linking failed", new IllegalStateException("link refused"), Map.of()));

        assertThat(line.get("exception").asText()).contains("java.lang.IllegalStateException: link refused");
    }

    @Test
    void encode_shouldRedactRegisteredSecretsInTheMessageAndTheException() throws Exception {
        SecretRegistry.global().reset(Pattern.compile("(?i).*token.*"));
        SecretRegistry.global().register("api_token", "s3cr3t-value");

        var line = encode(event(Level.ERROR, "Calling with s3cr3t-value", new IllegalStateException("bad s3cr3t-value"), Map.of()));

        assertThat(line.get("message").asText()).doesNotContain("s3cr3t-value");
        assertThat(line.get("exception").asText()).doesNotContain("s3cr3t-value");
    }

    @Test
    void encode_shouldWriteNullSourceLocation_whenTheCallerIsUnknown() throws Exception {
        var event = event(Level.INFO, "message", null, Map.of());
        event.setCallerData(new StackTraceElement[0]);

        var line = encode(event);

        assertThat(line.get("module").isNull()).isTrue();
        assertThat(line.get("line").isNull()).isTrue();
    }

    private JsonNode encode(LoggingEvent event) throws Exception {
        return JSON.readTree(new String(encoder.encode(event), UTF_8));
    }

    private LoggingEvent event(Level level, String message, Throwable throwable, Map<String, String> mdc) {
        var logger = context.getLogger("org.quaia.agents.IncidentTools");
        var event = new LoggingEvent(StructuredLogEncoderTest.class.getName(), logger, level, message, throwable, new Object[]{"PROJ-7"});
        event.setInstant(Instant.parse("2026-11-13T21:05:07.123456Z"));
        event.setMDCPropertyMap(mdc);
        event.setCallerData(new StackTraceElement[]{CALLER});
        return event;
    }

    @Nested
    class StructuredLogLineTests {
        private static final String STRUCTURED_LINE = """
                {"timestamp": "2026-05-04T10:33:56+00:00", "level": "INFO", "severity": "INFO", "message": "Step done", \
                "logger": "ui_agent", "module": "main", "line": 7, "agentName": "UI Agent", "taskId": "t-1", "agentId": null}""";

        record RenderedLine(String line, String rendered) {
        }

        @Test
        void renderLine_shouldTurnAStructuredLineIntoAReadableLine() {
            assertThat(StructuredLogLine.renderLine(STRUCTURED_LINE)).isEqualTo("2026-05-04T10:33:56+00:00 - ui_agent - INFO - Step done");
        }

        @Test
        void renderLine_shouldAppendTheExceptionTextOnANewLine() {
            var line = """
                    {"timestamp": "t", "level": "ERROR", "message": "Failed", "logger": "a", "exception": "Traceback: boom"}""";

            assertThat(StructuredLogLine.renderLine(line)).isEqualTo("t - a - ERROR - Failed\nTraceback: boom");
        }

        @ParameterizedTest
        @ValueSource(strings = {"2026-01-01 12:00:00,000 - agent - INFO - legacy text", "12:00:00.123 INFO Logger - logback", "[1, 2]",
                "{}"})
        void renderLine_shouldLeaveLinesOfOtherFormatsUntouched(String line) {
            assertThat(StructuredLogLine.renderLine(line)).isEqualTo(line);
            assertThat(StructuredLogLine.parse(line)).isEmpty();
        }

        @ParameterizedTest
        @MethodSource("referenceRenderings")
        void renderLine_shouldRenderLikeTheReference(RenderedLine reference) {
            assertThat(StructuredLogLine.renderLine(reference.line())).isEqualTo(reference.rendered());
        }

        @Test
        void parse_shouldReadEveryFieldTheReadersUse_andTreatANullFieldAsAbsent() {
            assertThat(StructuredLogLine.parse(STRUCTURED_LINE)).contains(new StructuredLogLine("2026-05-04T10:33:56+00:00", "INFO",
                    "ui_agent", "Step done", null, null, "UI Agent"));
            assertThat(StructuredLogLine.parse("{\"message\": \"m\", \"agentId\": \"ui-1\"}"))
                    .contains(new StructuredLogLine(null, null, null, "m", null, "ui-1", null));
        }

        @Test
        void parse_shouldReadALineTheEncoderWrote() {
            var context = new LoggerContext();
            context.setMDCAdapter(new LogbackMDCAdapter());
            var encoder = new StructuredLogEncoder();
            encoder.setContext(context);
            encoder.start();
            var event = new LoggingEvent(StructuredLogLineTests.class.getName(), context.getLogger("org.quaia.Agent"), Level.WARN,
                    "Retrying {}", new IllegalStateException("boom"), new Object[]{3});
            var line = new String(encoder.encode(event), StandardCharsets.UTF_8).strip();

            var parsed = StructuredLogLine.parse(line).orElseThrow();

            assertThat(parsed.level()).isEqualTo("WARNING");
            assertThat(parsed.logger()).isEqualTo("org.quaia.Agent");
            assertThat(parsed.message()).isEqualTo("Retrying 3");
            assertThat(parsed.timestamp()).isNotBlank();
            assertThat(parsed.exception()).startsWith("java.lang.IllegalStateException: boom");
            assertThat(parsed.render()).startsWith("%s - org.quaia.Agent - WARNING - Retrying 3\njava.lang.IllegalStateException: boom"
                    .formatted(parsed.timestamp()));
        }

        @Test
        void messageWithException_shouldBeTheMessageAlone_whenTheExceptionIsEmptyOrAbsent() {
            assertThat(new StructuredLogLine(null, null, null, "m", "", null, null).messageWithException()).isEqualTo("m");
            assertThat(new StructuredLogLine(null, null, null, "m", null, null, null).messageWithException()).isEqualTo("m");
            assertThat(new StructuredLogLine(null, null, null, "m", "e", null, null).messageWithException()).isEqualTo("m\ne");
        }

        @Test
        void renderLine_shouldRenderNullFieldsAsEmptyAndOtherValuesAsTheirJsonText() {
            assertThat(StructuredLogLine.renderLine("""
                    {"timestamp": null, "logger": null, "level": null, "message": null, "exception": null}"""))
                    .isEqualTo(" -  -  - ");
            assertThat(StructuredLogLine.renderLine("""
                    {"timestamp": "t", "logger": "a", "level": "INFO", "message": true, "exception": false}"""))
                    .isEqualTo("t - a - INFO - true\nfalse");
            assertThat(StructuredLogLine.renderLine("""
                    {"timestamp": "t", "logger": "a", "level": "INFO", "message": {"k": "v"}, "exception": ["e"]}"""))
                    .isEqualTo("t - a - INFO - {\"k\":\"v\"}\n[\"e\"]");
        }

        @Test
        void renderLine_shouldLeaveALineWithANonNumericNumberUntouched() {
            assertThat(StructuredLogLine.renderLine("{\"message\": NaN}")).isEqualTo("{\"message\": NaN}");
        }

        @Test
        void renderText_shouldRenderEveryLineOfAMixedChunk() {
            assertThat(StructuredLogLine.renderText("%s\nplain text line".formatted(STRUCTURED_LINE)))
                    .isEqualTo("2026-05-04T10:33:56+00:00 - ui_agent - INFO - Step done\nplain text line");
        }

        @ParameterizedTest
        @MethodSource("referenceLineSplits")
        void renderText_shouldEndALineWhereTheReferenceDoes(String text, String rendered) {
            assertThat(StructuredLogLine.renderText(text)).isEqualTo(rendered);
        }

        @ParameterizedTest
        @MethodSource("referenceLines")
        void lines_shouldSplitWhereTheReferenceDoes(String text, List<String> lines) {
            assertThat(StructuredLogLine.lines(text)).containsExactlyElementsOf(lines);
        }

        static List<Arguments> referenceLines() {
            return List.of(
                    arguments("a\u000Bb\fc\u001Cd\u001De\u001Ef\u0085g\u2028h\u2029i\r\nj\rk\nl",
                            List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l")),
                    arguments("x\n\n\n", List.of("x", "", "")),
                    arguments("", List.of()),
                    arguments("\n", List.of("")),
                    arguments("only", List.of("only")),
                    arguments("a\r\n\r\nb", List.of("a", "", "b")));
        }

        static List<Arguments> referenceLineSplits() {
            return List.of(
                    arguments("a\u000Bb\fc\u001Cd\u001De\u001Ef\u0085g\u2028h\u2029i\r\nj\rk\nl", "a\nb\nc\nd\ne\nf\ng\nh\ni\nj\nk\nl"),
                    arguments("x\n\n\n", "x\n\n"),
                    arguments("", ""),
                    arguments("\n", ""),
                    arguments("only", "only"),
                    arguments("a\r\n\r\nb", "a\n\nb"));
        }

        static List<RenderedLine> referenceRenderings() {
            try (var json = StructuredLogLineTests.class.getResourceAsStream("structured_log_lines.json")) {
                Map<String, List<RenderedLine>> renderings = new ObjectMapper().readValue(json, new TypeReference<>() {
                });
                return renderings.get("reference");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
