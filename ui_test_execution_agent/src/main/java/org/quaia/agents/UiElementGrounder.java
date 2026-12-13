// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.quaia.core.utils.JsonMappers;

import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;
import static dev.langchain4j.model.chat.request.ResponseFormatType.JSON;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.utils.NormalizedCoordinates.NORMALIZED_RANGE;

/**
 * Asks a vision model where a UI element is on a screenshot. General-purpose models are asked through a tool call, while a
 * dedicated GUI grounding model is asked through the request shape it was trained on - the two differ enough that they are
 * separate implementations rather than one call with a flag.
 */
public interface UiElementGrounder {

    /**
     * Returns the regions matching the element description, including any data it depends on, in the screenshot's coordinate
     * space, or an empty list when nothing was identified.
     */
    @NotNull
    List<Rectangle> locate(@NotNull String elementDescription, @NotNull BufferedImage screenshot);

    /**
     * Asks a general-purpose vision model through the project's agent framework: a system prompt describes the task and the model
     * reports the location by calling the final-result tool.
     */
    record ToolCallingUiElementGrounder(@NotNull UiElementGroundingAgent agent, @NotNull UiTestAgentConfig config)
            implements UiElementGrounder {

        @Override
        public @NotNull List<Rectangle> locate(@NotNull String elementDescription, @NotNull BufferedImage screenshot) {
            var imageContent = agent.getImageContentCreator(config).createImageContent(screenshot);
            var userMessage = userMessageContents(elementDescription);
            var executionResult = agent.executeAndGetResult(() -> agent.identifyElementRegions(userMessage, imageContent));
            var payload = executionResult.getResultPayload();
            if (!executionResult.isSuccess() || payload == null) {
                throw new IllegalStateException(
                        "Vision model failed to identify bounding boxes: %s".formatted(executionResult.getMessage()));
            }
            return payload.toRectangles(screenshot.getWidth(), screenshot.getHeight(), config.isBoundingBoxAlreadyNormalized());
        }
    }

    /**
     * Asks a GUI grounding model for an element's location, constraining the answer with a JSON schema rather
     * than collecting it through a tool call.
     */
    final class SchemaConstrainedUiElementGrounder implements UiElementGrounder {
        /**
         * Names the one configuration that empties the answer, because the raw symptom - a null text where valid JSON is
         * expected - points nowhere near its cause.
         */
        private static final String NO_CONTENT_MESSAGE = """
                The grounding model returned no content. A schema-constrained request must be sent with thinking disabled: \
                with thinking on, the chat template opens a think block, the schema has the model emit its answer immediately \
                inside it, and the whole valid answer is reported as reasoning while the content stays empty. Measured on \
                Holo3.1: identical answer and token count either way, only the field it arrives in changes.""";

        private final ChatModel chatModel;
        private final UiTestAgentConfig config;
        private final GroundingProtocol protocol;

        public SchemaConstrainedUiElementGrounder(@NotNull ChatModel chatModel, @NotNull UiTestAgentConfig config,
                                                  @NotNull GroundingProtocol protocol) {
            this.chatModel = chatModel;
            this.config = config;
            this.protocol = protocol;
        }

        @Override
        public @NotNull List<Rectangle> locate(@NotNull String elementDescription, @NotNull BufferedImage screenshot) {
            // No system message, and the image ahead of the text: the request H Company documents, which is what these models
            // were trained on.
            var userMessage = UserMessage.from(UiElementGroundingAgent.imageContentCreator(config).createImageContent(screenshot),
                    TextContent.from(protocol.instruction(elementDescription)));
            var request = ChatRequest.builder()
                    .messages(userMessage)
                    .responseFormat(protocol.responseFormat())
                    .build();
            var answer = chatModel.chat(request).aiMessage().text();
            if (answer == null || answer.isBlank()) {
                throw new IllegalStateException(NO_CONTENT_MESSAGE);
            }
            return protocol.toRectangles(answer, screenshot.getWidth(), screenshot.getHeight(),
                    config.isBoundingBoxAlreadyNormalized());
        }
    }

    /**
     * How a schema-constrained grounding request is phrased and its answer read back per model family, since each was trained on its
     * own localization format. It must never ask through a tool call: over the nine 4K baselines the same model scored 9/9
     * schema-constrained and 5/9 through a function call, missing entirely different parts of the screen.
     */
    enum GroundingProtocol {
        /**
         * H Company's official element localization instruction including its inline schema, which Holo3.1 was trained with and
         * without which the 35B misses the tightest targets, answered as a click position normalized to [0, 1000].
         */
        HOLO_CLICK_POSITION {
            /**
             * The guide's {@code VisualLocalizerOutput} schema, which its example interpolates into the instruction and sends
             * again as the structured output - the model was trained with it visible in both places.
             */
            private static final String SCHEMA = """
                    {"type":"object","title":"VisualLocalizerOutput",\
                    "properties":{"x":{"type":"integer","minimum":0,"maximum":1000,"description":"X coordinate as integer in [0, 1000]"},\
                    "y":{"type":"integer","minimum":0,"maximum":1000,"description":"Y coordinate as integer in [0, 1000]"}},\
                    "required":["x","y"]}""";

            private static final String INSTRUCTION_TEMPLATE = """
                    Localize an element on the GUI image according to the provided target and output a click position.
                     * You must output a valid JSON following the format: %s
                     Your target is:
                    %s
                    """;

            private static final ResponseFormat FORMAT = ResponseFormat.builder()
                    .type(JSON)
                    .jsonSchema(JsonSchema.builder()
                            .name("VisualLocalizerOutput")
                            .rootElement(JsonObjectSchema.builder()
                                    .addIntegerProperty("x", "X coordinate as integer in [0, 1000]")
                                    .addIntegerProperty("y", "Y coordinate as integer in [0, 1000]")
                                    .required("x", "y")
                                    .build())
                            .build())
                    .build();

            @Override
            public @NotNull String instruction(@NotNull String elementDescription) {
                return INSTRUCTION_TEMPLATE.formatted(SCHEMA, elementDescription);
            }

            @Override
            public @NotNull ResponseFormat responseFormat() {
                return FORMAT;
            }

            @Override
            public @NotNull List<Rectangle> toRectangles(@NotNull String rawAnswer, int imageWidth, int imageHeight,
                                                         boolean alreadyNormalized) {
                var position = parse(rawAnswer, VisualLocalizerOutput.class);
                return placeholderAround(toPixels(position.x(), imageWidth, alreadyNormalized),
                        toPixels(position.y(), imageHeight, alreadyNormalized));
            }
        },

        /**
         * Qwen's own {@code 2d_grounding} phrasing and key name, because asked for plain {@code x} and {@code y} keys Qwen answers
         * with the box's top-left corner instead of a click position.
         */
        QWEN_CLICK_POINT {
            private static final String INSTRUCTION_TEMPLATE = """
                    Localize an element on the GUI image according to the provided target and output a click position.

                    You must output a valid JSON following the format: \
                    {"point_2d": [x, y]}.

                    Your target is:
                    ```
                    %s
                    ```""";

            private static final ResponseFormat FORMAT = ResponseFormat.builder()
                    .type(JSON)
                    .jsonSchema(JsonSchema.builder()
                            .name("GroundingOutput")
                            .rootElement(JsonObjectSchema.builder()
                                    .addProperty("point_2d", JsonArraySchema.builder()
                                            .description("[x, y] of the click position, integers normalized to [0, 1000]")
                                            .items(new JsonIntegerSchema())
                                            .build())
                                    .required("point_2d")
                                    .build())
                            .build())
                    .build();

            @Override
            public @NotNull String instruction(@NotNull String elementDescription) {
                return INSTRUCTION_TEMPLATE.formatted(elementDescription);
            }

            @Override
            public @NotNull ResponseFormat responseFormat() {
                return FORMAT;
            }

            @Override
            public @NotNull List<Rectangle> toRectangles(@NotNull String rawAnswer, int imageWidth, int imageHeight,
                                                         boolean alreadyNormalized) {
                var point = parse(rawAnswer, ClickPoint.class).point();
                return placeholderAround(toPixels(point.get(0), imageWidth, alreadyNormalized),
                        toPixels(point.get(1), imageHeight, alreadyNormalized));
            }
        };

        static final int CLICK_POINT_PLACEHOLDER_SIZE = 50;

        public abstract @NotNull String instruction(@NotNull String elementDescription);

        public abstract @NotNull ResponseFormat responseFormat();

        public abstract @NotNull List<Rectangle> toRectangles(@NotNull String rawAnswer, int imageWidth, int imageHeight,
                                                              boolean alreadyNormalized);

        private static int toPixels(int coordinate, int imageExtent, boolean alreadyNormalized) {
            return alreadyNormalized ? coordinate * imageExtent / NORMALIZED_RANGE : coordinate;
        }

        /**
         * A grounding model predicts where to click, never how large the element is, so the extent is a placeholder the
         * locator's own filters accept rather than a measurement anything downstream should trust.
         */
        private static @NotNull List<Rectangle> placeholderAround(int x, int y) {
            return List.of(new Rectangle(x - CLICK_POINT_PLACEHOLDER_SIZE / 2, y - CLICK_POINT_PLACEHOLDER_SIZE / 2,
                    CLICK_POINT_PLACEHOLDER_SIZE, CLICK_POINT_PLACEHOLDER_SIZE));
        }

        private static <T> @NotNull T parse(@NotNull String rawAnswer, @NotNull Class<T> type) {
            try {
                return JsonMappers.PLAIN.readerFor(type).without(FAIL_ON_UNKNOWN_PROPERTIES).readValue(rawAnswer);
            } catch (IOException e) {
                var message = "Grounding model answered with '%s', which is not a valid %s".formatted(rawAnswer,
                        type.getSimpleName());
                throw new IllegalStateException(message, e);
            }
        }

        private record VisualLocalizerOutput(int x, int y) {
        }

        private record ClickPoint(@JsonProperty("point_2d") List<Integer> point) {
            private ClickPoint {
                if (point == null || point.size() < 2) {
                    throw new IllegalArgumentException("point_2d must carry an x and a y, got %s".formatted(point));
                }
            }
        }
    }
}