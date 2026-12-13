// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.JsonSchemaElementUtils;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;

/**
 * Collects the LLM requests of the running test and writes them as canonical JSON, so that two runs on the same code give the same bytes.
 * Values that a test run makes up (local ports, JUnit temporary directories, UUIDs) become placeholders; the capture is active only
 * between {@link #begin} and {@link #finish}.
 */
final class RequestCapture {
    static final String DIRECTORY_PROPERTY = "capture.requests.dir";

    private static final String INDENT = "  ";
    private static final String LINE_FEED = "\n";
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .build();
    private static final ObjectWriter WRITER = MAPPER.writer(new DefaultPrettyPrinter()
            .withObjectIndenter(new DefaultIndenter(INDENT, LINE_FEED))
            .withArrayIndenter(new DefaultIndenter(INDENT, LINE_FEED)));
    private static final Comparator<Entry> ENTRY_ORDER = Comparator.comparing(Entry::firstUserMessage)
            .thenComparingInt(Entry::messageCount)
            .thenComparing(Entry::serialised);
    private static final Comparator<ToolSpecification> TOOL_ORDER = Comparator.comparing(ToolSpecification::name);
    private static final AtomicReference<RequestCapture> ACTIVE = new AtomicReference<>();
    private static final String SEPARATORS = "[\\\\/]+";
    private static final Pattern LOCAL_PORT = Pattern.compile("localhost:\\d+");
    private static final Pattern TEMP_DIRECTORY = temporaryDirectoryPattern();
    private static final Pattern UUID_TEXT = Pattern.compile("\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b",
            Pattern.CASE_INSENSITIVE);

    private final @NotNull Path file;
    private final @NotNull List<Entry> entries = new CopyOnWriteArrayList<>();

    private RequestCapture(@NotNull Path file) {
        this.file = file;
    }

    static void begin(@NotNull Path file) {
        ACTIVE.set(new RequestCapture(file));
    }

    static void recordIfActive(@NotNull ChatRequest request) {
        var capture = ACTIVE.get();
        if (capture != null) {
            capture.entries.add(Entry.of(request));
        }
    }

    static void finish() {
        var capture = ACTIVE.getAndSet(null);
        if (capture != null) {
            capture.write();
        }
    }

    private void write() {
        var requests = entries.stream().sorted(ENTRY_ORDER).map(Entry::request).toList();
        try {
            Files.createDirectories(file.getParent());
            var content = numberUuids(withoutHostValues(WRITER.writeValueAsString(requests)));
            Files.writeString(file, content + LINE_FEED, UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write the captured requests to %s".formatted(file), e);
        }
    }

    /** Matches the JUnit temporary directories under the system temporary directory, however often the path is escaped in the JSON. */
    private static @NotNull Pattern temporaryDirectoryPattern() {
        var temporaryDirectory = Arrays.stream(System.getProperty("java.io.tmpdir").split(SEPARATORS))
                .filter(segment -> !segment.isEmpty())
                .map(Pattern::quote)
                .collect(joining(SEPARATORS));
        return Pattern.compile("%s%s%sjunit-\\d+".formatted(SEPARATORS.replace("+", "*"), temporaryDirectory, SEPARATORS));
    }

    private static @NotNull String withoutHostValues(@NotNull String text) {
        return TEMP_DIRECTORY.matcher(LOCAL_PORT.matcher(text).replaceAll("localhost:{port}")).replaceAll("{tempDir}");
    }

    private static @NotNull String withoutUuids(@NotNull String text) {
        return UUID_TEXT.matcher(text).replaceAll("{uuid}");
    }

    /** Names each distinct UUID by the order of its first appearance, so that equal ids stay equal and different ids stay different. */
    private static @NotNull String numberUuids(@NotNull String text) {
        var numbers = new HashMap<String, Integer>();
        return UUID_TEXT.matcher(text).replaceAll(match -> {
            var number = numbers.computeIfAbsent(match.group().toLowerCase(), _ -> numbers.size() + 1);
            return "{uuid-%d}".formatted(number);
        });
    }

    private static @NotNull Object parse(@NotNull String json) {
        try {
            return MAPPER.readValue(json, Object.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A part of a captured request is not valid JSON", e);
        }
    }

    private static @NotNull String serialise(@NotNull CapturedRequest request) {
        try {
            return MAPPER.writeValueAsString(request);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A captured request cannot be serialised", e);
        }
    }

    private record Entry(@NotNull String firstUserMessage, int messageCount, @NotNull CapturedRequest request,
                         @NotNull String serialised) {

        static @NotNull Entry of(@NotNull ChatRequest chatRequest) {
            var request = CapturedRequest.of(chatRequest);
            return new Entry(sortKey(firstUserMessageOf(chatRequest.messages())), chatRequest.messages().size(), request,
                    sortKey(serialise(request)));
        }

        private static @NotNull String firstUserMessageOf(@NotNull List<ChatMessage> messages) {
            return messages.stream()
                    .filter(UserMessage.class::isInstance)
                    .findFirst()
                    .map(ChatMessageSerializer::messageToJson)
                    .orElse("");
        }

        private static @NotNull String sortKey(@NotNull String text) {
            return withoutUuids(withoutHostValues(text));
        }
    }

    private record CapturedRequest(@NotNull Object messages, @NotNull List<Object> toolSpecifications, @NotNull Parameters parameters) {

        static @NotNull CapturedRequest of(@NotNull ChatRequest request) {
            var toolSpecifications = request.toolSpecifications().stream()
                    .sorted(TOOL_ORDER)
                    .map(specification -> parse(specification.toJson()))
                    .toList();
            return new CapturedRequest(parse(ChatMessageSerializer.messagesToJson(request.messages())), toolSpecifications,
                    Parameters.of(request));
        }
    }

    private record Parameters(@Nullable String modelName, @Nullable Double temperature, @Nullable Double topP, @Nullable Integer topK,
                              @Nullable Double frequencyPenalty, @Nullable Double presencePenalty, @Nullable Integer maxOutputTokens,
                              @Nullable List<String> stopSequences, @Nullable String toolChoice,
                              @Nullable CapturedResponseFormat responseFormat) {

        static @NotNull Parameters of(@NotNull ChatRequest request) {
            var toolChoice = request.toolChoice();
            return new Parameters(request.modelName(), request.temperature(), request.topP(), request.topK(), request.frequencyPenalty(),
                    request.presencePenalty(), request.maxOutputTokens(), request.stopSequences(),
                    toolChoice == null ? null : toolChoice.name(), CapturedResponseFormat.of(request.responseFormat()));
        }
    }

    private record CapturedResponseFormat(@NotNull String type, @Nullable CapturedJsonSchema jsonSchema) {

        static @Nullable CapturedResponseFormat of(@Nullable ResponseFormat format) {
            return format == null ? null : new CapturedResponseFormat(format.type().name(), CapturedJsonSchema.of(format.jsonSchema()));
        }
    }

    private record CapturedJsonSchema(@Nullable String name, @NotNull Map<String, Object> rootElement) {

        static @Nullable CapturedJsonSchema of(@Nullable JsonSchema schema) {
            return schema == null ? null : new CapturedJsonSchema(schema.name(), JsonSchemaElementUtils.toMap(schema.rootElement()));
        }
    }
}
