// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.quaia.core.model.ModelFactory.ModelAddress;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import org.jetbrains.annotations.NotNull;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BaseUiAgent.VisionBasedAgent;
import org.quaia.agents.UiElementGroundingAgent.IdentifiedRegions;
import org.quaia.core.dto.FinalResult;
import org.quaia.model.ImageContentCreator;

import java.awt.*;
import java.awt.Rectangle;
import java.util.List;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static org.quaia.utils.NormalizedCoordinates.NORMALIZED_RANGE;

/**
 * Locates a UI element on a screenshot. The shape in which the model reports that location - two opposite corners or a click
 * position plus a size - is chosen by configuration and wired in as the agent's system prompt and final-result tool.
 */
public interface UiElementGroundingAgent extends BaseUiAgent<IdentifiedRegions>, VisionBasedAgent {
    Result<String> identifyElementRegions(@UserMessage List<Content> userMessage, @UserMessage ImageContent screenshot);

    /**
     * Exposed statically as well, because {@link UiElementGrounder.SchemaConstrainedUiElementGrounder} asks the same model without going
     * through an agent and has to encode its screenshots the same way.
     */
    static ImageContentCreator imageContentCreator(UiTestAgentConfig config) {
        return new ImageContentCreator(config.getElementBoundingBoxAgentImageDetailLevel(),
                ModelAddress.parse(config.getElementBoundingBoxAgentModel()).route(), config.getMaxModelImagePixels());
    }

    @Override
    default String getAgentTaskDescription() {
        return "Identifying the location of the UI element";
    }

    @Override
    default @NotNull ImageContentCreator getImageContentCreator(@NotNull UiTestAgentConfig config) {
        return imageContentCreator(config);
    }

    /**
     * The outcome of visual grounding, whichever shape the model reported it in. Lets the element locator work with on-screen
     * rectangles without knowing whether the model returned two opposite corners or a click position plus a size.
     */
    interface IdentifiedRegions extends FinalResult {

        /**
         * Converts the identified regions to rectangles in the coordinate space of the screenshot sent to the model, reading the
         * coordinates as normalized to [0, 1000] when {@code alreadyNormalized} is set and as pixels otherwise.
         */
        @NotNull
        List<Rectangle> toRectangles(int imageWidth, int imageHeight, boolean alreadyNormalized);
    }

    @Description("the list of all identified bounding boxes")
    record BoundingBoxes(List<BoundingBox> boundingBoxes) implements IdentifiedRegions {
        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static BoundingBoxes endExecutionAndGetFinalResult(
                @P(FINAL_RESULT_PARAM_DESCRIPTION) BoundingBoxes result) {
            return result;
        }

        @Override
        public @NotNull List<Rectangle> toRectangles(int imageWidth, int imageHeight, boolean alreadyNormalized) {
            return boundingBoxes.stream()
                    .map(boundingBox -> boundingBox.getActualBoundingBox(imageWidth, imageHeight, alreadyNormalized))
                    .toList();
        }
    }

    @Description("a single bounding box with coordinates")
    record BoundingBox(
            @Description("The y-coordinate of the top-left corner (y_min)") int y1,
            @Description("The x-coordinate of the top-left corner (x_min)") int x1,
            @Description("The y-coordinate of the bottom-right corner (y_max)") int y2,
            @Description("The x-coordinate of the bottom-right corner (x_max)") int x2) {
        public Rectangle getActualBoundingBox(int actualImageWidth, int actualImageHeight, boolean isAlreadyNormalized) {
            if (isAlreadyNormalized) {
                var actualX1 = x1 * actualImageWidth / NORMALIZED_RANGE;
                var actualY1 = y1 * actualImageHeight / NORMALIZED_RANGE;
                var actualX2 = x2 * actualImageWidth / NORMALIZED_RANGE;
                var actualY2 = y2 * actualImageHeight / NORMALIZED_RANGE;
                return new Rectangle(actualX1, actualY1, actualX2 - actualX1, actualY2 - actualY1);
            } else {
                // Coordinates are absolute
                return new Rectangle(x1, y1, x2 - x1, y2 - y1);
            }
        }
    }

    /**
     * A single located UI element as the position to click plus its size, where a zero width or height means nothing was identified.
     * Grounding models localize one target at a time, so the locator wraps it into the list its pipeline works with.
     */
    @Description("the identified UI element: the position to click plus the size of that element")
    record ElementRegion(
            @Description("The x-coordinate of the position to click on the element") int x,
            @Description("The y-coordinate of the position to click on the element") int y,
            @Description("The width of the element, 0 if no element was identified") int width,
            @Description("The height of the element, 0 if no element was identified") int height) implements IdentifiedRegions {

        @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
        public static ElementRegion endExecutionAndGetFinalResult(@P(FINAL_RESULT_PARAM_DESCRIPTION) ElementRegion result) {
            return result;
        }

        @Override
        public @NotNull List<Rectangle> toRectangles(int imageWidth, int imageHeight, boolean alreadyNormalized) {
            if (width <= 0 || height <= 0) {
                return List.of();
            }
            if (!alreadyNormalized) {
                return List.of(centeredRectangle(x, y, width, height));
            }
            return List.of(centeredRectangle(x * imageWidth / NORMALIZED_RANGE, y * imageHeight / NORMALIZED_RANGE,
                    width * imageWidth / NORMALIZED_RANGE, height * imageHeight / NORMALIZED_RANGE));
        }

        private static @NotNull Rectangle centeredRectangle(int centerX, int centerY, int width, int height) {
            return new Rectangle(centerX - width / 2, centerY - height / 2, width, height);
        }
    }
}
