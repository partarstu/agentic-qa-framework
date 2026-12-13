// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.quaia.agents.UiStateCheckAgent;
import org.quaia.core.security.SecretRegistry;
import org.quaia.core.utils.CommonUtils;
import org.quaia.utils.UiCommonUtils;

import java.awt.*;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;
import org.mockito.Mock;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KeyboardToolsTest {

    private Robot robot;
    private MockedStatic<UiCommonUtils> commonUtilsMockedStatic;
    private MockedStatic<CommonUtils> coreUtilsMockedStatic;
    private MockedStatic<Toolkit> toolkitMockedStatic;
    private Clipboard clipboard;
    private KeyboardTools keyboardTools;

    @Mock
    private UiStateCheckAgent uiStateCheckAgent;

    @BeforeEach
    void setUp() {
        robot = mock(Robot.class);
        clipboard = mock(Clipboard.class);
        uiStateCheckAgent = mock(UiStateCheckAgent.class);
        keyboardTools = new KeyboardTools(uiStateCheckAgent);

        commonUtilsMockedStatic = mockStatic(UiCommonUtils.class);
        commonUtilsMockedStatic.when(UiCommonUtils::getRobot).thenReturn(robot);

        coreUtilsMockedStatic = mockStatic(CommonUtils.class);
        coreUtilsMockedStatic.when(() -> CommonUtils.isNotBlank(anyString())).thenCallRealMethod();
        coreUtilsMockedStatic.when(() -> CommonUtils.isNotBlank(null)).thenReturn(false);
        coreUtilsMockedStatic.when(() -> CommonUtils.isBlank(anyString())).thenCallRealMethod();
        coreUtilsMockedStatic.when(() -> CommonUtils.sleepMillis(anyInt())).thenAnswer(_ -> null);

        Toolkit toolkit = mock(Toolkit.class);
        when(toolkit.getSystemClipboard()).thenReturn(clipboard);

        toolkitMockedStatic = mockStatic(Toolkit.class);
        toolkitMockedStatic.when(Toolkit::getDefaultToolkit).thenReturn(toolkit);
    }

    @AfterEach
    void tearDown() {
        commonUtilsMockedStatic.close();
        coreUtilsMockedStatic.close();
        toolkitMockedStatic.close();
    }

    @Test
    @DisplayName("typeText should type text")
    void typeTextShouldType() {
        String text = "abc";

        keyboardTools.typeText(text, "true");

        // Verify clear actions (Ctrl+A, Backspace) - VK_A is used for both Ctrl+A and
        // typing 'a'
        verify(robot, times(1)).keyPress(KeyEvent.VK_CONTROL);
        verify(robot, times(1)).keyRelease(KeyEvent.VK_CONTROL);
        verify(robot, times(1)).keyPress(KeyEvent.VK_BACK_SPACE);
        verify(robot, times(1)).keyRelease(KeyEvent.VK_BACK_SPACE);

        // Verify typing 'a', 'b', 'c' (VK_A pressed twice: once for Ctrl+A, once for
        // 'a')
        verify(robot, times(2)).keyPress(KeyEvent.VK_A);
        verify(robot, times(2)).keyRelease(KeyEvent.VK_A);
        verify(robot, times(1)).keyPress(KeyEvent.VK_B);
        verify(robot, times(1)).keyRelease(KeyEvent.VK_B);
        verify(robot, times(1)).keyPress(KeyEvent.VK_C);
        verify(robot, times(1)).keyRelease(KeyEvent.VK_C);
    }

    @Test
    @DisplayName("typeText resolves a secret placeholder into the real value at the keyboard")
    void typeTextShouldResolveSecretPlaceholder() {
        SecretRegistry.global().reset(Pattern.compile("(?i).*password.*"));
        try {
            SecretRegistry.global().register("password", "abcd");

            keyboardTools.typeText("{{secret:password}}", "false");

            // The real value is typed character by character, while the placeholder's braces and colon would have gone
            // through the clipboard fallback instead.
            verify(robot, times(1)).keyPress(KeyEvent.VK_A);
            verify(robot, times(1)).keyPress(KeyEvent.VK_B);
            verify(robot, times(1)).keyPress(KeyEvent.VK_C);
            verify(robot, times(1)).keyPress(KeyEvent.VK_D);
            verifyNoInteractions(clipboard);
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }
    }

    @Test
    @DisplayName("pasteText resolves a secret placeholder into the real value at the clipboard")
    void pasteTextShouldResolveSecretPlaceholder() {
        SecretRegistry.global().reset(Pattern.compile("(?i).*password.*"));
        try {
            SecretRegistry.global().register("password", "s3cr3t-value");
            var pasted = ArgumentCaptor.forClass(StringSelection.class);

            keyboardTools.pasteText("{{secret:password}}", "false");

            verify(clipboard).setContents(pasted.capture(), any());
            assertThat(pasted.getValue().getTransferData(DataFlavor.stringFlavor)).isEqualTo("s3cr3t-value");
        } catch (Exception e) {
            throw new AssertionError("The pasted content could not be read", e);
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }
    }

    @Test
    @DisplayName("clearData should clear")
    void clearDataShouldClear() {
        keyboardTools.clearData();

        verify(robot).keyPress(KeyEvent.VK_CONTROL);
        verify(robot).keyPress(KeyEvent.VK_A);
        verify(robot).keyRelease(KeyEvent.VK_CONTROL);
        verify(robot).keyRelease(KeyEvent.VK_A);
        verify(robot).keyPress(KeyEvent.VK_BACK_SPACE);
        verify(robot).keyRelease(KeyEvent.VK_BACK_SPACE);
    }

    @Test
    @DisplayName("pressKey should press and release a single key")
    void pressKeyShouldPressAndReleaseSingleKey() {
        keyboardTools.pressKey("A");
        verify(robot).keyPress(KeyEvent.VK_A);
        verify(robot).keyRelease(KeyEvent.VK_A);
    }

    @Test
    @DisplayName("pressKeys should press and release multiple keys")
    void pressKeysShouldPressAndReleaseMultipleKeys() {
        keyboardTools.pressKeys("Ctrl", "C");
        verify(robot).keyPress(KeyEvent.VK_CONTROL);
        verify(robot).keyPress(KeyEvent.VK_C);
        verify(robot).keyRelease(KeyEvent.VK_CONTROL);
        verify(robot).keyRelease(KeyEvent.VK_C);
    }

    @Test
    @DisplayName("typeText should handle non-ASCII characters with copy-paste")
    void typeTextShouldHandleNonAsciiWithCopyPaste() {
        String text = "你好";

        keyboardTools.typeText(text, "true");

        // Verify clipboard was set for each non-ASCII character
        verify(clipboard, times(2)).setContents(any(StringSelection.class), any());

        // Verify Ctrl+V was pressed for each character (plus once for Ctrl+A during
        // clear)
        // Clear: Ctrl+A, Backspace, then two characters: Ctrl+V (twice)
        verify(robot, times(3)).keyPress(KeyEvent.VK_CONTROL); // 1x for clear (Ctrl+A), 2x for paste
        verify(robot, times(2)).keyPress(KeyEvent.VK_V);
        verify(robot, times(3)).keyRelease(KeyEvent.VK_CONTROL);
        verify(robot, times(2)).keyRelease(KeyEvent.VK_V);
    }
}
