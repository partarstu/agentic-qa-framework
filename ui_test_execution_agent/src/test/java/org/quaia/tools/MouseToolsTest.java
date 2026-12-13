// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.data.message.ImageContent.DetailLevel;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.service.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.UiStateCheckAgent;
import org.quaia.core.model.ModelFactory.ProviderRoute;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.agents.UiStateCheckAgent.UiStateCheckResult;
import org.quaia.model.ImageContentCreator;
import org.quaia.tools.ElementLocatorTools.LocatedElementInfo;
import org.quaia.tools.MouseTools.ScrollDirection;
import org.quaia.utils.NormalizedCoordinates.ScreenRegion;
import org.quaia.utils.UiCommonUtils;

import java.awt.*;
import java.awt.event.InputEvent;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TIMEOUT;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

import org.mockito.Mockito;

@ExtendWith(MockitoExtension.class)
class MouseToolsTest {
    // Twice as wide as high, so a normalized x maps to twice its value and a normalized y to itself
    private static final Dimension SCREEN_SIZE = new Dimension(2000, 1000);

    @Mock
    private Robot mockRobot;
    @Mock
    private UiTestAgentConfig mockConfig;
    @Mock
    private Toolkit mockToolkit;
    @Mock
    private UiStateCheckAgent stateCheckAgent;

    private final LocatedElements locatedElements = new LocatedElements();
    private MouseTools mouseTools;
    private MockedStatic<Toolkit> toolkitMockedStatic;
    private MockedStatic<UiCommonUtils> uiCommonUtils;

    @BeforeEach
    void setUp() throws Exception {
        toolkitMockedStatic = mockStatic(Toolkit.class);
        toolkitMockedStatic.when(Toolkit::getDefaultToolkit).thenReturn(mockToolkit);
        lenient().when(mockToolkit.getScreenSize()).thenReturn(SCREEN_SIZE);

        uiCommonUtils = mockStatic(UiCommonUtils.class);
        uiCommonUtils.when(UiCommonUtils::getRobot).thenReturn(mockRobot);
        uiCommonUtils.when(UiCommonUtils::getScreenSize).thenReturn(SCREEN_SIZE);

        mouseTools = new MouseTools(stateCheckAgent, mockConfig, locatedElements);
    }

    @AfterEach
    void tearDown() {
        uiCommonUtils.close();
        toolkitMockedStatic.close();
    }

    @Test
    void rightMouseClick_shouldClick_whenCoordinatesAreValid() {
        int x = 100;
        int y = 200;

        locate(x, y);

        mouseTools.rightMouseClick(x, y);

        verify(mockRobot).mouseMove(200, 200);
        verify(mockRobot).mousePress(InputEvent.BUTTON3_DOWN_MASK);
        verify(mockRobot).mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
    }

    @Test
    void rightMouseClick_shouldThrowException_whenCoordinatesAreInvalid() {
        assertThatThrownBy(() -> mouseTools.rightMouseClick(-1, 100))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Invalid coordinates");
    }

    @Test
    void leftMouseClick_shouldClick_whenCoordinatesAreValid() {
        int x = 150;
        int y = 250;

        locate(x, y);

        mouseTools.leftMouseClick(x, y);

        verify(mockRobot).mouseMove(300, 250);
        verify(mockRobot).mousePress(InputEvent.BUTTON1_DOWN_MASK);
        verify(mockRobot).mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    @Test
    void leftMouseClick_shouldRejectWithoutClicking_whenCoordinatesAreScreenPixels() {
        assertThatThrownBy(() -> mouseTools.leftMouseClick(2294, 785))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("Invalid coordinates: x=2294, y=785. Coordinates must be integers in [0, 1000], normalized to the " +
                        "screen, exactly as returned by the UI element location tool.")
                .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                .isEqualTo(TRANSIENT_TOOL_ERROR);
        verifyNoInteractions(mockRobot);
    }

    @Test
    void leftMouseClick_shouldClickTheLastScreenPixel_whenCoordinatesAreTheFarEdge() {
        locate(1000, 1000);

        mouseTools.leftMouseClick(1000, 1000);

        verify(mockRobot).mouseMove(1999, 999);
    }

    @Test
    void clickElementUntilStateAchieved_shouldRejectWithoutClicking_whenThePointIsAPlaceholderOutsideTheLocatedElement() {
        locatedElements.add(new LocatedElementInfo("Discard", "e1", 720, 80, new ScreenRegion(700, 70, 40, 20)));

        assertThatThrownBy(() -> mouseTools.clickElementUntilStateAchieved(0, 0, "The changes are discarded"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("The point (0, 0) lies outside every UI element located in this step. Use the center coordinates which the " +
                        "location tool returned: 'Discard' at (720, 80).")
                .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                .isEqualTo(TRANSIENT_TOOL_ERROR);
        verifyNoInteractions(mockRobot, stateCheckAgent);
    }

    @Test
    void leftMouseClick_shouldRejectWithoutClicking_whenNoElementWasLocatedInThisStep() {
        assertThatThrownBy(() -> mouseTools.leftMouseClick(500, 500))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageStartingWith("No UI element has been located in this step, so the point (500, 500) is not a located position.");
        verifyNoInteractions(mockRobot);
    }

    @Test
    void leftMouseClick_shouldRejectWithoutClicking_whenTheElementWasLocatedInAPreviousStep() {
        locate(150, 250);
        locatedElements.startNewStep();

        assertThatThrownBy(() -> mouseTools.leftMouseClick(150, 250)).isInstanceOf(ToolExecutionException.class);
        verifyNoInteractions(mockRobot);
    }

    @Test
    void leftMouseClick_shouldClick_whenThePointLiesInsideTheLocatedElementButOffItsCenter() {
        locatedElements.add(new LocatedElementInfo("Discard", "e1", 720, 80, new ScreenRegion(700, 70, 40, 20)));

        mouseTools.leftMouseClick(740, 90);

        verify(mockRobot).mouseMove(1480, 90);
    }

    private void locate(int x, int y) {
        locatedElements.add(new LocatedElementInfo("Target", "e1", x, y, new ScreenRegion(x, y, 0, 0)));
    }

    @Test
    void leftMouseDoubleClick_shouldDoubleClick_whenCoordinatesAreValid() {
        int x = 10;
        int y = 20;

        locate(x, y);

        mouseTools.leftMouseDoubleClick(x, y);

        verify(mockRobot).mouseMove(20, 20);
        // Double click involves press-release twice
        verify(mockRobot, Mockito.times(2)).mousePress(InputEvent.BUTTON1_DOWN_MASK);
        verify(mockRobot, Mockito.times(2)).mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    @Test
    void moveMouseTo_shouldMove_whenCoordinatesAreValid() {
        int x = 500;
        int y = 500;

        locate(x, y);

        mouseTools.moveMouseTo(x, y);

        verify(mockRobot).mouseMove(1000, 500);
    }

    @Test
    void clickAndDrag_shouldDragByTheScreenDistanceOfTheNormalizedOffsets() {
        mockScreen();
        uiCommonUtils.when(UiCommonUtils::getMouseLocation).thenReturn(new Point(100, 100));

        mouseTools.clickAndDrag(50, -20);

        verify(mockRobot).mousePress(InputEvent.BUTTON1_DOWN_MASK);
        verify(mockRobot).mouseMove(200, 80);
        verify(mockRobot).mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    @Test
    void clickAndDrag_shouldRejectWithoutDragging_whenOffsetExceedsTheScreen() {
        assertThatThrownBy(() -> mouseTools.clickAndDrag(0, -1001))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Offsets must be integers in [-1000, 1000]");
        verifyNoInteractions(mockRobot);
    }

    @Test
    void scrollUntilStateAchieved_shouldScrollDownByConfiguredNotches_untilStateIsReached() {
        stubStateChecks(false, false, true);

        mockScreen();
        String result = mouseTools.scrollUntilStateAchieved(ScrollDirection.DOWN, "The footer is visible");

        assertThat(result).isEqualTo("The expected state 'The footer is visible' has been reached, the action is complete.");
        verify(mockRobot, times(2)).mouseWheel(3);
        verifyNoMoreInteractions(mockRobot);
    }

    @Test
    void clickElementUntilStateAchieved_shouldClick_untilStateIsReached() {
        stubStateChecks(false, true);

        mockScreen();
        locate(10, 20);
        String result = mouseTools.clickElementUntilStateAchieved(10, 20, "The menu is open");

        assertThat(result).isEqualTo("The expected state 'The menu is open' has been reached, the action is complete.");
        verify(mockRobot).mouseMove(20, 20);
        verify(mockRobot).mousePress(InputEvent.BUTTON1_DOWN_MASK);
        verify(mockRobot).mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    @Test
    void scrollUntilStateAchieved_shouldScrollUpWithNegativeNotches() {
        stubStateChecks(false, true);

        mockScreen();
        mouseTools.scrollUntilStateAchieved(ScrollDirection.UP, "The header is visible");

        verify(mockRobot).mouseWheel(-3);
        verifyNoMoreInteractions(mockRobot);
    }

    @Test
    void scrollUntilStateAchieved_shouldSendTheExpectedStateAndThePerformedActionAsSectionsBeforeTheScreenshot() {
        lenient().when(mockConfig.getMouseScrollNotchesPerAttempt()).thenReturn(3);
        when(mockConfig.getMaxActionExecutionDurationMillis()).thenReturn(10_000);
        when(mockConfig.getActionRetryPolicy()).thenReturn(new RetryPolicy(1, 0, 0));
        when(stateCheckAgent.getImageContentCreator(mockConfig))
                .thenReturn(new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000));
        when(stateCheckAgent.executeAndGetResult(any())).thenAnswer(invocation -> {
            invocation.<Supplier<Result<?>>>getArgument(0).get();
            return stateCheck(true);
        });

        mockScreen();
        mouseTools.scrollUntilStateAchieved(ScrollDirection.DOWN, "The footer is visible");

        verify(stateCheckAgent).check(eq(List.of(TextContent.from("""
                ## Expected state of the screen
                The footer is visible

                ## Performed action
                Scrolling mouse wheel down until The footer is visible

                ## Screenshot"""))), any());
    }

    @Test
    void scrollUntilStateAchieved_shouldNotScroll_whenStateIsAlreadyReached() {
        stubStateChecks(true);

        mockScreen();
        String result = mouseTools.scrollUntilStateAchieved(ScrollDirection.DOWN, "The footer is visible");

        assertThat(result).isEqualTo("The expected state 'The footer is visible' has been reached, the action is complete.");
        verify(mockRobot, never()).mouseWheel(anyInt());
    }

    @Test
    void scrollUntilStateAchieved_shouldFailWithTimeout_whenStateIsNeverReached() {
        stubStateChecks(false);
        when(mockConfig.getMaxActionExecutionDurationMillis()).thenReturn(0);

        mockScreen();
        assertThatThrownBy(() -> mouseTools.scrollUntilStateAchieved(ScrollDirection.DOWN, "The footer is visible"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("Failed to reach expected state 'The footer is visible' after scrolling down within the timeout " +
                        "of 0 millis")
                .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                .isEqualTo(TIMEOUT);
        verify(mockRobot).mouseWheel(3);
    }

    @Test
    void scrollUntilStateAchieved_shouldReject_whenExpectedStateIsBlank() {
        when(mockConfig.getMouseScrollNotchesPerAttempt()).thenReturn(3);

        assertThatThrownBy(() -> mouseTools.scrollUntilStateAchieved(ScrollDirection.DOWN, " "))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Expected state description cannot be empty");
        verifyNoInteractions(mockRobot, stateCheckAgent);
    }

    @Test
    void scrollUntilStateAchieved_shouldReject_whenDirectionIsMissing() {
        assertThatThrownBy(() -> mouseTools.scrollUntilStateAchieved(null, "The footer is visible"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Scroll direction must be provided");
        verifyNoInteractions(mockRobot, stateCheckAgent);
    }

    private void stubStateChecks(Boolean first, Boolean... next) {
        lenient().when(mockConfig.getMouseScrollNotchesPerAttempt()).thenReturn(3);
        lenient().when(mockConfig.getMaxActionExecutionDurationMillis()).thenReturn(10_000);
        when(mockConfig.getActionRetryPolicy()).thenReturn(new RetryPolicy(1, 0, 0));
        when(stateCheckAgent.getImageContentCreator(mockConfig))
                .thenReturn(new ImageContentCreator(DetailLevel.LOW, ProviderRoute.GEMINI_API, 1_000_000));
        var nextResults = Arrays.stream(next).map(MouseToolsTest::stateCheck).toArray(OperationExecutionResult[]::new);
        when(stateCheckAgent.executeAndGetResult(any())).thenReturn(stateCheck(first), nextResults);
    }

    private static OperationExecutionResult<UiStateCheckResult> stateCheck(boolean reached) {
        return new OperationExecutionResult<>(SUCCESS, "ok", new UiStateCheckResult(reached, "checked"));
    }

    private void mockScreen() {
        uiCommonUtils.when(UiCommonUtils::captureScreen).thenReturn(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB));
    }
}