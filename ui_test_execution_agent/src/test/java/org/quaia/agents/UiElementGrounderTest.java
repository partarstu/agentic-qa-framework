// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.service.Result;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.UiElementGrounder.GroundingProtocol;
import org.quaia.agents.UiElementGrounder.ToolCallingUiElementGrounder;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.model.ImageContentCreator;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.agents.UiElementGrounder.GroundingProtocol.HOLO_CLICK_POSITION;
import static org.quaia.agents.UiElementGrounder.GroundingProtocol.QWEN_CLICK_POINT;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;

class UiElementGrounderTest {
    @Nested
    class GroundingProtocolTests {
        private static final int IMAGE_WIDTH = 2000;
        private static final int IMAGE_HEIGHT = 1000;

        @Test
        void shouldCarryTheTargetTextIntoTheInstruction() {
            for (var protocol : GroundingProtocol.values()) {
                assertThat(protocol.instruction("the hour segment of the pickup time field"))
                        .as("instruction of %s", protocol)
                        .contains("the hour segment of the pickup time field");
            }
        }

        @Test
        void shouldConstrainTheAnswerWithAJsonSchema() {
            for (var protocol : GroundingProtocol.values()) {
                assertThat(protocol.responseFormat().jsonSchema()).as("schema of %s", protocol).isNotNull();
            }
        }

        @Test
        void shouldRejectAnAnswerWhichIsNotTheAgreedShape() {
            for (var protocol : GroundingProtocol.values()) {
                assertThatThrownBy(() -> protocol.toRectangles("not json at all", IMAGE_WIDTH, IMAGE_HEIGHT, true))
                        .as("rejection by %s", protocol)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("not json at all");
            }
        }

        @Test
        void holoShouldCentreAPlaceholderOnTheReportedPoint() {
            var rectangles = HOLO_CLICK_POSITION.toRectangles("""
                    {"x": 500, "y": 500}""", IMAGE_WIDTH, IMAGE_HEIGHT, true);

            assertThat(rectangles).containsExactly(new Rectangle(975, 475, 50, 50));
        }

        @Test
        void holoShouldTakeThePointAsPixelsWhenItIsNotNormalized() {
            var rectangles = HOLO_CLICK_POSITION.toRectangles("""
                    {"x": 640, "y": 480}""", IMAGE_WIDTH, IMAGE_HEIGHT, false);

            assertThat(rectangles).containsExactly(new Rectangle(615, 455, 50, 50));
        }

        /** H Company's own answers carry the action name alongside the point, and reading it back must not choke on it. */
        @Test
        void holoShouldIgnoreTheActionNameTheModelReportsAlongsideThePoint() {
            var rectangles = HOLO_CLICK_POSITION.toRectangles("""
                    {"action": "click_absolute", "x": 500, "y": 500}""", IMAGE_WIDTH, IMAGE_HEIGHT, true);

            assertThat(rectangles).containsExactly(new Rectangle(975, 475, 50, 50));
        }

        @Test
        void qwenShouldCentreAPlaceholderOnTheReportedPoint() {
            var rectangles = QWEN_CLICK_POINT.toRectangles("""
                    {"point_2d": [500, 500]}""", IMAGE_WIDTH, IMAGE_HEIGHT, true);

            assertThat(rectangles).containsExactly(new Rectangle(975, 475, 50, 50));
        }

        @Test
        void qwenShouldTakeThePointAsPixelsWhenItIsNotNormalized() {
            var rectangles = QWEN_CLICK_POINT.toRectangles("""
                    {"point_2d": [640, 480]}""", IMAGE_WIDTH, IMAGE_HEIGHT, false);

            assertThat(rectangles).containsExactly(new Rectangle(615, 455, 50, 50));
        }

        @Test
        void qwenShouldRejectAPointWhichIsMissingACoordinate() {
            assertThatThrownBy(() -> QWEN_CLICK_POINT.toRectangles("""
                    {"point_2d": [500]}""", IMAGE_WIDTH, IMAGE_HEIGHT, true))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @ExtendWith(MockitoExtension.class)
    @Nested
    class ToolCallingUiElementGrounderTests {
        @Mock
        private UiElementGroundingAgent agent;
        @Mock
        private UiTestAgentConfig config;

        @Test
        void locate_shouldSendTheElementDescriptionVerbatimBeforeTheScreenshot() {
            var screenshot = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
            var imageContentCreator = mock(ImageContentCreator.class);
            var imageContent = mock(ImageContent.class);
            when(agent.getImageContentCreator(config)).thenReturn(imageContentCreator);
            when(imageContentCreator.createImageContent(screenshot)).thenReturn(imageContent);
            when(agent.executeAndGetResult(any())).thenAnswer(invocation -> {
                invocation.<Supplier<Result<?>>>getArgument(0).get();
                return new OperationExecutionResult<>(ERROR, "no boxes", null);
            });
            var grounder = new ToolCallingUiElementGrounder(agent, config);

            assertThatThrownBy(() -> grounder.locate("The 'Save' button of {{form}}", screenshot))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Vision model failed to identify bounding boxes: no boxes");
            verify(agent).identifyElementRegions(List.of(TextContent.from("The 'Save' button of {{form}}")), imageContent);
        }
    }
}
