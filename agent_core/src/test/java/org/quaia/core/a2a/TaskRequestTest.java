// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.VideoContent;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class TaskRequestTest {
    private static final String PNG_BASE64 = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3});
    private static final String PDF_BASE64 = Base64.getEncoder().encodeToString("%PDF-1.7".getBytes(UTF_8));

    @Test
    void from_shouldJoinTheTextPartsWithLineBreaks() {
        var request = TaskRequest.from("task-1", message(new TextPart("first"), new TextPart("second")));

        assertThat(request.taskId()).isEqualTo("task-1");
        assertThat(request.text()).isEqualTo("first\nsecond");
        assertThat(request.files()).isEmpty();
    }

    @Test
    void textOf_shouldTrimTheTextPartsAndLeaveOutBlankOnes() {
        assertThat(TaskRequest.textOf(message(new TextPart("  first "), new TextPart(" "), new TextPart("second\n")))).hasValue("first\nsecond");
    }

    @Test
    void textOf_shouldBeEmpty_whenTheMessageHasNoText() {
        assertThat(TaskRequest.textOf(message(new TextPart("  "), file("image/png", "screen.png", PNG_BASE64)))).isEmpty();
        assertThat(TaskRequest.from("task-1", message(file("image/png", "screen.png", PNG_BASE64))).text()).isEmpty();
    }

    @Test
    void from_shouldTurnImagePdfAndTextFilesIntoModelContents() {
        var text = Base64.getEncoder().encodeToString("log line".getBytes(UTF_8));
        var request = TaskRequest.from("task-1", message(new TextPart("input"),
                file("image/png", "screen.png", PNG_BASE64), file("application/pdf", "spec.pdf", PDF_BASE64),
                file("text/plain", "run.log", text)));

        assertThat(request.files()).hasSize(3);
        assertThat(request.files().get(0)).isInstanceOfSatisfying(ImageContent.class, image -> {
            assertThat(image.image().base64Data()).isEqualTo(PNG_BASE64);
            assertThat(image.image().mimeType()).isEqualTo("image/png");
        });
        assertThat(request.files().get(1)).isInstanceOfSatisfying(PdfFileContent.class, pdf -> {
            assertThat(pdf.pdfFile().base64Data()).isEqualTo(PDF_BASE64);
            assertThat(pdf.pdfFile().mimeType()).isEqualTo("application/pdf");
        });
        assertThat(request.files().get(2)).isEqualTo(TextContent.from("log line"));
    }

    @Test
    void from_shouldTurnVideoAndAudioFilesIntoModelContents_andKeepThemAsAttachments() {
        var request = TaskRequest.from("task-1", message(new TextPart("input"),
                file("video/webm", "run.webm", PNG_BASE64), file("audio/mpeg", "call.mp3", PDF_BASE64)));

        assertThat(request.files()).hasSize(2);
        assertThat(request.files().get(0)).isInstanceOfSatisfying(VideoContent.class, video -> {
            assertThat(video.video().base64Data()).isEqualTo(PNG_BASE64);
            assertThat(video.video().mimeType()).isEqualTo("video/webm");
        });
        assertThat(request.files().get(1)).isInstanceOfSatisfying(AudioContent.class, audio -> {
            assertThat(audio.audio().base64Data()).isEqualTo(PDF_BASE64);
            assertThat(audio.audio().mimeType()).isEqualTo("audio/mpeg");
        });
        assertThat(request.attachments()).extracting(TaskRequest.Attachment::fileName).containsExactly("run.webm", "call.mp3");
    }

    @Test
    void from_shouldLogTheNumberOfFilesPassedToTheModel() {
        var logged = loggedMessagesOf(TaskRequest.class, () -> TaskRequest.from("task-1",
                message(new TextPart("input"), file("image/png", "a.png", PNG_BASE64), file("image/png", "b.png", PNG_BASE64))));

        assertThat(logged).contains("Passing 2 file(s) to LLM context.");
    }

    @Test
    void from_shouldLeaveOutAndLogAFileOfAMediaTypeTheModelCannotTake() {
        var logged = loggedMessagesOf(TaskRequest.class, () -> {
            var request = TaskRequest.from("task-1", message(new TextPart("input"), file("application/zip", "bundle.zip", PNG_BASE64)));

            assertThat(request.files()).isEmpty();
        });

        assertThat(logged).anyMatch(line -> line.contains("bundle.zip") && line.contains("application/zip"));
        assertThat(logged).noneMatch(line -> line.startsWith("Passing"));
    }

    @Test
    void from_shouldIgnoreFilesByReferenceAndDataParts() {
        var request = TaskRequest.from("task-1", message(new TextPart("input"),
                new FilePart(new FileWithUri("image/png", "remote.png", "https://example.com/remote.png")),
                new DataPart(Map.of("key", "value"))));

        assertThat(request.text()).isEqualTo("input");
        assertThat(request.files()).isEmpty();
        assertThat(request.attachments()).isEmpty();
        assertThat(request.toUserMessage().contents()).containsExactly(TextContent.from("input"));
    }

    @Test
    void from_shouldKeepTheDataOfTheDataPartsInTheirOrder_leavingOutADataPartWithoutData() {
        var request = TaskRequest.from("task-1", message(new DataPart(Map.of("storyKey", "PROJ-1")), new TextPart("Design PROJ-1"),
                new DataPart(List.of("PROJ-2")), new DataPart(null)));

        assertThat(request.data()).containsExactly(Map.of("storyKey", "PROJ-1"), List.of("PROJ-2"));
    }

    @Test
    void singleData_shouldReject_whenTheOneDataPartHoldsNoJsonObject() {
        var request = TaskRequest.from("task-1", message(new DataPart(List.of("PROJ-1"))));

        assertThatThrownBy(() -> request.singleData(StoryData.class, "story"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("The data part does not hold a story: ");
    }

    @Test
    void singleData_shouldCountADataPartThatHoldsNoJsonObject() {
        var request = TaskRequest.from("task-1", message(new DataPart(Map.of("storyKey", "PROJ-1")), new DataPart(List.of("PROJ-2"))));

        assertThatThrownBy(() -> request.singleData(StoryData.class, "story"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The message must carry exactly one data part with the story, but carries 2");
    }

    @Test
    void singleData_shouldReadTheOneDataPartIntoTheRecord_fromItsCamelCaseFields() {
        var request = TaskRequest.from("task-1", message(new TextPart("Design PROJ-1"),
                new DataPart(Map.of("storyKey", "PROJ-1", "acceptanceCriteria", List.of("AC-1", "AC-2")))));

        assertThat(request.singleData(StoryData.class, "story")).isEqualTo(new StoryData("PROJ-1", List.of("AC-1", "AC-2")));
    }

    @Test
    void singleData_shouldReject_whenTheRequestCarriesNoDataPart() {
        var request = TaskRequest.from("task-1", message(new TextPart("Design PROJ-1")));

        assertThatThrownBy(() -> request.singleData(StoryData.class, "story"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The message must carry exactly one data part with the story, but carries 0");
    }

    @Test
    void singleData_shouldReject_whenTheRequestCarriesSeveralDataParts() {
        var story = new DataPart(Map.of("storyKey", "PROJ-1"));
        var request = TaskRequest.from("task-1", message(story, story));

        assertThatThrownBy(() -> request.singleData(StoryData.class, "story"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The message must carry exactly one data part with the story, but carries 2");
    }

    @Test
    void singleData_shouldReject_whenTheDataPartHasAFieldTheRecordDoesNotHave() {
        var request = TaskRequest.from("task-1", message(new DataPart(Map.of("storyKey", "PROJ-1", "uploaded", true))));

        assertThatThrownBy(() -> request.singleData(StoryData.class, "story"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("The data part does not hold a story: ")
                .hasMessageContaining("uploaded");
    }

    @Test
    void singleData_shouldReject_whenTheRecordRefusesTheData() {
        var request = TaskRequest.from("task-1", message(new DataPart(Map.of("storyKey", " "))));

        assertThatThrownBy(() -> request.singleData(StoryData.class, "story"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The data part does not hold a story: The story key is blank");
    }

    @Test
    void singleData_shouldReadTheOneJsonObjectOfAMessage_withoutTheRestOfTheRequest() {
        var data = TaskRequest.dataOf(message(new TextPart("Design"), new DataPart(Map.of("storyKey", "PROJ-3"))));

        assertThat(TaskRequest.singleData(data, StoryData.class, "story")).isEqualTo(new StoryData("PROJ-3", null));
    }

    record StoryData(String storyKey, List<String> acceptanceCriteria) {
        StoryData {
            if (storyKey.isBlank()) {
                throw new IllegalArgumentException("The story key is blank");
            }
        }
    }

    @Test
    void from_shouldKeepEveryFileWithInlineBytesAsAnAttachment_evenOneTheModelCannotTake() {
        var zipBase64 = Base64.getEncoder().encodeToString(new byte[]{80, 75, 3, 4});

        var request = TaskRequest.from("task-1", message(new TextPart("input"), file("image/png", "screen.png", PNG_BASE64),
                file("application/zip", "bundle.zip", zipBase64)));

        assertThat(request.attachments()).extracting(TaskRequest.Attachment::fileName).containsExactly("screen.png", "bundle.zip");
        assertThat(request.attachments().getFirst().content()).containsExactly(1, 2, 3);
        assertThat(request.attachments().getLast().content()).containsExactly(80, 75, 3, 4);
    }

    @Test
    void contentsUnder_shouldDelimitTheTextAsASection_followedByTheFiles() {
        var image = ImageContent.from("cG5n", "image/png");
        var request = new TaskRequest("task-1", "Review PROJ-7\n# not a heading", List.of(image), List.of());

        assertThat(request.contentsUnder("Review request", "empty"))
                .containsExactly(TextContent.from("## Review request\nReview PROJ-7\n\\# not a heading"), image);
    }

    @Test
    void contentsUnder_shouldHoldOnlyTheFiles_whenTheTextIsBlank() {
        var image = ImageContent.from("cG5n", "image/png");

        var request = new TaskRequest("task-1", " ", List.of(image), List.of());

        assertThat(request.contentsUnder("Review request", "empty")).containsExactly(image);
    }

    @Test
    void contentsUnder_shouldRejectTheRequestWithTheMessage_whenItHasNeitherTextNorFiles() {
        var request = new TaskRequest("task-1", " ", List.of(), List.of());

        assertThatThrownBy(() -> request.contentsUnder("Review request", "The request names no issue."))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("The request names no issue.");
    }

    @Test
    void attachmentContent_shouldFail_whenTheContentIsNotBase64() {
        var attachment = new TaskRequest.Attachment("broken.bin", "not base64!");

        assertThatThrownBy(attachment::content).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toUserMessage_shouldPutTheTextBeforeTheFiles() {
        var request = TaskRequest.from("task-1", message(new TextPart("input"), file("image/png", "screen.png", PNG_BASE64)));

        var contents = request.toUserMessage().contents();

        assertThat(contents).hasSize(2);
        assertThat(contents.getFirst()).isEqualTo(TextContent.from("input"));
        assertThat(contents.getLast()).isInstanceOf(ImageContent.class);
    }

    private static FilePart file(String mediaType, String name, String base64) {
        return new FilePart(new FileWithBytes(mediaType, name, base64));
    }

    private static Message message(Part<?>... parts) {
        return Message.builder().role(Message.Role.ROLE_USER).parts(List.of(parts)).messageId("message-1").build();
    }
}
