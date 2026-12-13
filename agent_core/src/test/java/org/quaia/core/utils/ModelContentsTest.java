// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.VideoContent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Base64;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class ModelContentsTest {
    private static final byte[] BYTES = {1, 2, 3};
    private static final String BASE64 = Base64.getEncoder().encodeToString(BYTES);

    @Test
    void of_shouldGiveAnImage_forAnImageMediaType() {
        assertThat(ModelContents.of(BYTES, "image/png")).get().isInstanceOfSatisfying(ImageContent.class, image -> {
            assertThat(image.image().base64Data()).isEqualTo(BASE64);
            assertThat(image.image().mimeType()).isEqualTo("image/png");
        });
    }

    @Test
    void of_shouldGiveAPdf_forAPdf() {
        assertThat(ModelContents.of(BYTES, "application/pdf")).get().isInstanceOfSatisfying(PdfFileContent.class,
                pdf -> assertThat(pdf.pdfFile().base64Data()).isEqualTo(BASE64));
    }

    @Test
    void of_shouldGiveTheDecodedText_forATextMediaType() {
        var text = "Übersicht {\"id\": 1}";

        assertThat(ModelContents.of(text.getBytes(UTF_8), "text/plain")).get()
                .isInstanceOfSatisfying(TextContent.class, content -> assertThat(content.text()).isEqualTo(text));
    }

    @Test
    void of_shouldGiveAVideo_forAVideoMediaType() {
        assertThat(ModelContents.of(BASE64, "video/mp4")).get().isInstanceOfSatisfying(VideoContent.class, video -> {
            assertThat(video.video().base64Data()).isEqualTo(BASE64);
            assertThat(video.video().mimeType()).isEqualTo("video/mp4");
        });
    }

    @Test
    void of_shouldGiveAnAudioFile_forAnAudioMediaType() {
        assertThat(ModelContents.of(BASE64, "audio/wav")).get().isInstanceOfSatisfying(AudioContent.class, audio -> {
            assertThat(audio.audio().base64Data()).isEqualTo(BASE64);
            assertThat(audio.audio().mimeType()).isEqualTo("audio/wav");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/zip", "application/json", "application/octet-stream", "image", "", "imagery/png"})
    void of_shouldGiveNothing_forAMediaTypeNoModelTakes(String mediaType) {
        assertThat(ModelContents.of(BASE64, mediaType)).isEmpty();
    }
}
