// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.utils;

/**
 * The section headings shared by the action and verification user messages. They are the terms the action and verification
 * system prompts use for the same data.
 */
public final class UserMessageSections {
    public static final String ACTION_LABEL = "Action";
    public static final String PRECONDITION_LABEL = "Precondition";
    public static final String ACTION_DATA_LABEL = "Data relevant to this action";
    public static final String ADDITIONAL_INFO_LABEL = "Additional info";
    public static final String TARGET_ELEMENT_ID_LABEL = "Target UI element ID";
    public static final String SCREENSHOT_LABEL = "Screenshot";

    private UserMessageSections() {
    }
}
