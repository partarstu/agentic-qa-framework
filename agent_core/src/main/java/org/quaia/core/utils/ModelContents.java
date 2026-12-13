// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.VideoContent;
import org.jetbrains.annotations.NotNull;

import java.util.Base64;
import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Turns a file into the content a model receives, chosen by the file's media type. */
public final class ModelContents {
    private static final String PDF_MEDIA_TYPE = "application/pdf";
    private static final String TEXT_TYPE = "text";

    private ModelContents() {
    }

    /**
     * The model content of a file given as Base64: an image, a PDF, the decoded text of a {@code text/*} file, a video or an audio
     * file; empty for a media type no model takes.
     *
     * @throws IllegalArgumentException if the content of a text file is not valid Base64
     */
    public static @NotNull Optional<Content> of(@NotNull String base64Content, @NotNull String mediaType) {
        if (mediaType.equals(PDF_MEDIA_TYPE)) {
            return Optional.of(PdfFileContent.from(base64Content, mediaType));
        }
        return switch (topLevelTypeOf(mediaType)) {
            case "image" -> Optional.of(ImageContent.from(base64Content, mediaType));
            case TEXT_TYPE -> Optional.of(TextContent.from(new String(Base64.getDecoder().decode(base64Content), UTF_8)));
            case "video" -> Optional.of(VideoContent.from(base64Content, mediaType));
            case "audio" -> Optional.of(AudioContent.from(base64Content, mediaType));
            default -> Optional.empty();
        };
    }

    private static String topLevelTypeOf(String mediaType) {
        int separator = mediaType.indexOf('/');
        return separator < 0 ? "" : mediaType.substring(0, separator);
    }

    /** The model content of a file given as bytes, as {@link #of(String, String)} maps it. */
    public static @NotNull Optional<Content> of(byte @NotNull [] content, @NotNull String mediaType) {
        if (topLevelTypeOf(mediaType).equals(TEXT_TYPE)) {
            return Optional.of(TextContent.from(new String(content, UTF_8)));
        }
        return of(Base64.getEncoder().encodeToString(content), mediaType);
    }
}
