// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.utils.JsonMappers;
import org.quaia.core.utils.ModelContents;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.quaia.core.utils.CommonUtils.isNotBlank;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;

/**
 * The request of an A2A task: the text of the message and the files it carries, both as the agent's model receives them, each file part
 * with inline bytes as it came, for the agents that store them, and the JSON data of its data parts, for the agents that read one.
 */
public record TaskRequest(@NotNull String taskId, @NotNull String text, @NotNull List<Content> files,
                          @NotNull List<Attachment> attachments, @NotNull List<Object> data) {
    private static final Logger LOG = LoggerFactory.getLogger(TaskRequest.class);

    public TaskRequest {
        files = List.copyOf(files);
        attachments = List.copyOf(attachments);
        data = List.copyOf(data);
    }

    public TaskRequest(@NotNull String taskId, @NotNull String text, @NotNull List<Content> files, @NotNull List<Attachment> attachments) {
        this(taskId, text, files, attachments, List.of());
    }

    /**
     * A file part of the request with inline bytes.
     *
     * @param fileName      the name the sender gave the file, or {@code null}
     * @param base64Content the bytes of the file, Base64-encoded as the message carries them
     */
    public record Attachment(@Nullable String fileName, @NotNull String base64Content) {

        /**
         * The bytes of the file.
         *
         * @throws IllegalArgumentException if the content is not valid Base64
         */
        public byte[] content() {
            return Base64.getDecoder().decode(base64Content);
        }
    }

    /**
     * Reads the text of the message and turns each file part with inline bytes into model content; a file of a media type no model
     * takes is logged and left out of the model content, but kept among the attachments.
     */
    public static @NotNull TaskRequest from(@NotNull String taskId, @NotNull Message message) {
        var files = new ArrayList<Content>();
        var attachments = new ArrayList<Attachment>();
        for (var part : partsOf(message)) {
            if (part instanceof FilePart(FileWithBytes file, _)) {
                toContent(file).ifPresent(files::add);
                attachments.add(new Attachment(file.name(), file.bytes()));
            }
        }
        if (!files.isEmpty()) {
            LOG.info("Passing {} file(s) to LLM context.", files.size());
        }
        return new TaskRequest(taskId, textOf(message).orElse(""), files, attachments, dataOf(message));
    }

    /** The JSON data of the message's data parts, in their order; a data part without data is left out. */
    public static @NotNull List<Object> dataOf(@NotNull Message message) {
        var data = new ArrayList<Object>();
        for (var part : partsOf(message)) {
            if (part instanceof DataPart(Object partData, _, _) && partData != null) {
                data.add(partData);
            }
        }
        return List.copyOf(data);
    }

    /**
     * Reads the one data part of the request into the record.
     *
     * @param content what the data part holds, as the error messages name it, e.g. {@code "test case"}
     * @throws IllegalArgumentException when the request carries no data part or several, or its data does not match the record
     */
    public <T> @NotNull T singleData(@NotNull Class<T> type, @NotNull String content) {
        return singleData(data, type, content);
    }

    /**
     * Reads the data of the one data part into the record, rejecting a field the record does not have.
     *
     * @param content what the data part holds, as the error messages name it, e.g. {@code "test case"}
     * @throws IllegalArgumentException when there is no data part or several, or its data does not match the record
     */
    public static <T> @NotNull T singleData(@NotNull List<Object> data, @NotNull Class<T> type, @NotNull String content) {
        if (data.size() != 1) {
            throw new IllegalArgumentException(
                    "The message must carry exactly one data part with the %s, but carries %d".formatted(content, data.size()));
        }
        try {
            return JsonMappers.fromData(data.getFirst(), type);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The data part does not hold a %s: %s".formatted(content, e.getMessage()), e);
        }
    }

    /** The trimmed, non-blank text parts of the message joined by line breaks, or nothing when it has no text. */
    public static @NotNull Optional<String> textOf(@NotNull Message message) {
        var texts = new ArrayList<String>();
        for (var part : partsOf(message)) {
            if (part instanceof TextPart(var partText, _, _) && isNotBlank(partText)) {
                texts.add(partText.trim());
            }
        }
        return texts.isEmpty() ? Optional.empty() : Optional.of(String.join("\n", texts));
    }

    private static List<Part<?>> partsOf(Message message) {
        return Objects.requireNonNullElse(message.parts(), List.of());
    }

    /**
     * The request as the model reads it: the text under a section with the title, which delimits it as the data it is, then the files.
     *
     * @throws IllegalArgumentException with {@code emptyRequestMessage} when the request has neither text nor files
     */
    public @NotNull List<Content> contentsUnder(@NotNull String sectionTitle, @NotNull String emptyRequestMessage) {
        var section = section(SECTION_LEVEL, sectionTitle, text);
        if (section.isEmpty() && files.isEmpty()) {
            throw new IllegalArgumentException(emptyRequestMessage);
        }
        var contents = new ArrayList<Content>(files.size() + 1);
        if (!section.isEmpty()) {
            contents.addAll(userMessageContents(section));
        }
        contents.addAll(files);
        return List.copyOf(contents);
    }

    /** The user message of the model: the text first, then the files. */
    public @NotNull UserMessage toUserMessage() {
        var contents = new ArrayList<Content>(files.size() + 1);
        contents.add(TextContent.from(text));
        contents.addAll(files);
        return UserMessage.from(contents);
    }

    private static Optional<Content> toContent(FileWithBytes file) {
        var content = ModelContents.of(file.bytes(), file.mimeType());
        if (content.isEmpty()) {
            LOG.warn("Leaving out the file '{}' of the request: the model takes no content of the media type {}", file.name(),
                    file.mimeType());
        }
        return content;
    }
}
