// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.agents.UiStateCheckAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.security.SecretRegistry;

import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.util.*;

import static java.awt.Toolkit.getDefaultToolkit;
import static java.awt.event.KeyEvent.*;
import static java.lang.Character.isUpperCase;
import static java.util.Arrays.stream;
import static java.util.stream.IntStream.range;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.utils.UiCommonUtils.*;
import static org.quaia.core.utils.CommonUtils.*;

@UiAgentRequestScope
public class KeyboardTools extends UiAbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(KeyboardTools.class);
    private static final Map<String, Integer> actionableKeyCodeByNameMap = getActionableKeyCodesByName();
    private static final int MAX_KEY_INDEX = 120000;
    private static final int KEYBOARD_ACTION_DELAY_MILLIS = 500;
    private static final int AUTO_DELAY = 10;

    public KeyboardTools(UiStateCheckAgent uiStateCheckAgent) {
        super(uiStateCheckAgent);
    }

    @Tool(value = "Presses the specified keyboard key. Use this tool when you need to press a single keyboard key.")
    public void pressKey(
            @P(value = "The specific value of a keyboard key which needs to be pressed, e.g. 'Ctrl', 'Enter', 'A', '1', 'Shift' etc.") String keyboardKey) {
        if (keyboardKey == null || keyboardKey.isBlank()) {
            throw retryable("In order to press a keyboard key it can't be empty");
        }
        try {
            getRobot().setAutoDelay(AUTO_DELAY);
            int keyCode = getKeyCode(keyboardKey);
            getRobot().keyPress(keyCode);
            getRobot().keyRelease(keyCode);
        } catch (Exception e) {
            throw rethrowAsToolException(e, "pressing key '%s'".formatted(keyboardKey));
        }
    }

    @Tool(value = "Presses the specified sequence of keyboard keys. Use this tool when you need to press a combination or sequence of"
            +
            " multiple keyboard keys at the same time.")
    public void pressKeys(
            @P("A non-empty array of values each representing the keyboard key which needs to be " +
                    "pressed, e.g. 'Ctrl', 'Enter', 'A', '1', 'Shift' etc.") String... keyboardKeys) {
        if (keyboardKeys == null || keyboardKeys.length == 0) {
            throw retryable("In order to press keyboard keys combination it can't be empty");
        }
        var validKeys = stream(keyboardKeys)
                .filter(key -> key != null && !key.isBlank())
                .toList();
        if (validKeys.isEmpty()) {
            throw retryable("All keys provided are empty");
        }

        try {
            getRobot().setAutoDelay(AUTO_DELAY);
            validKeys.stream().map(KeyboardTools::getKeyCode).forEach(getRobot()::keyPress);
            validKeys.stream().map(KeyboardTools::getKeyCode).forEach(getRobot()::keyRelease);
        } catch (Exception e) {
            throw rethrowAsToolException(e, "pressing keys '%s'".formatted(Arrays.toString(keyboardKeys)));
        }
    }

    @Tool(value = "Types (enters, inputs) the specified text using the keyboard. Normally you would first click the element with a "
            +
            "mouse in order to get the focus on the element and only then call this tool. If the content of the target UI "
            +
            "element might not be empty, it can be wiped out before typing if the corresponding boolean parameter is set.")
    public void typeText(
            @P(value = "The text to be typed.") String text,
            @P(value = "A boolean which defines if existing contents of the UI element, in which the text should be input, need to be "
                    +
                    "wiped out before input") String wipeOutOldContent) {
        if (text == null) {
            throw retryable("Text which needs to be input can't be NULL");
        }
        if (isNotBlank(wipeOutOldContent)
                && !List.of("true", "false").contains(wipeOutOldContent.trim().toLowerCase())) {
            throw retryable(
                    ("Got incorrect value for the variable which defines if the content should be wiped " +
                            "out. Expected boolean value, got : {%s}").formatted(wipeOutOldContent));
        }
        // The keyboard is the boundary that consumes the value, so this is the only place where a secret placeholder is
        // turned back into the real text. The resolved text never appears in a log line or an exception message.
        var resolvedText = SecretRegistry.global().resolve(text);
        try {
            getRobot().setAutoDelay(AUTO_DELAY);
            if (isBlank(wipeOutOldContent) || Boolean.parseBoolean(wipeOutOldContent)) {
                selectAndDeleteContent();
            }

            for (char ch : resolvedText.toCharArray()) {
                if (isAsciiPrintable(ch)) {
                    try {
                        typeCharacter(ch);
                    } catch (Exception e) {
                        // The character itself is not logged: the typed text may be a secret resolved a few lines above.
                        LOG.info("Couldn't type a character using keyboard keys, falling back to copy-paste.", e);
                        copyPaste(ch);
                    }
                } else {
                    copyPaste(ch);
                }
            }
        } catch (Exception e) {
            throw rethrowAsToolException(e, "typing the provided text");
        }
    }

    @Tool(value = "Clears (wipes out) data inside some input UI element by first selecting the whole content and then clicking the delete"
            +
            " button. Normally you would first click the element with a mouse in order to get the focus.")
    public void clearData() {
        try {
            getRobot().setAutoDelay(AUTO_DELAY);
            selectAndDeleteContent();
        } catch (Exception e) {
            throw rethrowAsToolException(e, "clearing data using keyboard");
        }
    }

    @Tool(value = "Pastes the specified text using the clipboard (Ctrl+V). This is an alternative to typing text character by character."
            +
            " Use this tool when you need to paste long texts or texts containing special characters. Normally you would first click the"
            +
            " element with a mouse in order to get the focus on the element and only then call this tool. If the content of the target UI"
            +
            " element might not be empty, it can be wiped out before pasting if the corresponding boolean parameter is set.")
    public void pasteText(
            @P(value = "The text to be pasted.") String text,
            @P(value = "A boolean which defines if existing contents of the UI element, in which the text should be pasted, need to be "
                    +
                    "wiped out before pasting") String wipeOutOldContent) {
        if (text == null) {
            throw retryable("Text which needs to be pasted can't be NULL");
        }
        if (isNotBlank(wipeOutOldContent)
                && !List.of("true", "false").contains(wipeOutOldContent.trim().toLowerCase())) {
            throw retryable(
                    ("Got incorrect value for the variable which defines if the content should be wiped " +
                            "out. Expected boolean value, got : {%s}").formatted(wipeOutOldContent));
        }
        var resolvedText = SecretRegistry.global().resolve(text);
        try {
            getRobot().setAutoDelay(AUTO_DELAY);
            if (isBlank(wipeOutOldContent) || Boolean.parseBoolean(wipeOutOldContent)) {
                selectAndDeleteContent();
            }
            copyPasteText(resolvedText);
        } catch (Exception e) {
            throw rethrowAsToolException(e, "pasting the provided text");
        }
    }

    private static void selectAndDeleteContent() {
        getRobot().keyPress(VK_CONTROL);
        getRobot().keyPress(VK_A);
        getRobot().keyRelease(VK_CONTROL);
        getRobot().keyRelease(VK_A);
        getRobot().keyPress(VK_BACK_SPACE);
        getRobot().keyRelease(VK_BACK_SPACE);
        sleepMillis(KEYBOARD_ACTION_DELAY_MILLIS);
    }

    private static void copyPaste(char ch) {
        try {
            getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(String.valueOf(ch)), null);
            getRobot().keyPress(VK_CONTROL);
            getRobot().keyPress(VK_V);
            getRobot().keyRelease(VK_CONTROL);
            getRobot().keyRelease(VK_V);
        } catch (Exception ex) {
            String message = "Got error while copy-pasting '%s' character.".formatted(ch);
            LOG.error(message, ex);
            throw new RuntimeException(ex);
        }
    }

    private static void copyPasteText(String text) {
        try {
            getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
            getRobot().keyPress(VK_CONTROL);
            getRobot().keyPress(VK_V);
            getRobot().keyRelease(VK_V);
            getRobot().keyRelease(VK_CONTROL);
            sleepMillis(KEYBOARD_ACTION_DELAY_MILLIS);
        } catch (Exception ex) {
            String message = "Got error while copy-pasting text.";
            LOG.error(message, ex);
            throw new RuntimeException(ex);
        }
    }

    private static boolean isAsciiPrintable(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static void typeCharacter(char ch) {
        try {
            int keyCode = getKeyCode(ch).orElseGet(() -> getKeyCode(String.valueOf(ch)));
            if (isUpperCase(ch)) {
                getRobot().keyPress(VK_SHIFT);
            }
            getRobot().keyPress(keyCode);
            getRobot().keyRelease(keyCode);
            if (isUpperCase(ch)) {
                getRobot().keyRelease(VK_SHIFT);
            }
        } catch (IllegalArgumentException e) {
            LOG.error(
                    "Can't type character '{}' as it can't be mapped to a key code. Trying to fall back to copy-paste",
                    ch);
            throw e;
        }
    }

    private static int getKeyCode(String keyboardKeyName) {
        if (!actionableKeyCodeByNameMap.containsKey(keyboardKeyName.toLowerCase())) {
            throw new IllegalArgumentException(
                    "There is no keyboard key with the name '%s'".formatted(keyboardKeyName));
        }
        return actionableKeyCodeByNameMap.get(keyboardKeyName.toLowerCase());
    }

    private static Map<String, Integer> getActionableKeyCodesByName() {
        Map<String, Integer> result = new HashMap<>();
        range(0, MAX_KEY_INDEX)
                .filter(ind -> ind != VK_UNDEFINED)
                .forEach(ind -> {
                    String keyText = getKeyText(ind);
                    String lowerCaseKeyText = keyText.toLowerCase();
                    if (!lowerCaseKeyText.contains("unknown")) {
                        result.put(lowerCaseKeyText, ind);
                    }
                });
        result.put("ctrl", VK_CONTROL);
        result.put("alt", VK_ALT);
        result.put("shift", VK_SHIFT);
        result.put("enter", VK_ENTER);
        result.put("backspace", VK_BACK_SPACE);
        result.put("delete", VK_DELETE);
        result.put("tab", VK_TAB);
        result.put("escape", VK_ESCAPE);
        result.put("up", VK_UP);
        result.put("down", VK_DOWN);
        result.put("left", VK_LEFT);
        result.put("right", VK_RIGHT);
        result.put("home", VK_HOME);
        result.put("end", VK_END);
        result.put("page up", VK_PAGE_UP);
        result.put("page down", VK_PAGE_DOWN);
        result.put("caps lock", VK_CAPS_LOCK);
        result.put("num lock", VK_NUM_LOCK);
        result.put("scroll lock", VK_SCROLL_LOCK);
        result.put("print screen", VK_PRINTSCREEN);
        result.put("pause", VK_PAUSE);
        result.put("insert", VK_INSERT);
        return result;
    }

    private static Optional<Integer> getKeyCode(char c) {
        return Optional.of(KeyEvent.getExtendedKeyCodeForChar(c)).filter(code -> code != VK_UNDEFINED);
    }
}
