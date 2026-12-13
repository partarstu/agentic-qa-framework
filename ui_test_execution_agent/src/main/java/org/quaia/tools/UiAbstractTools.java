// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.quaia.agents.UiStateCheckAgent;
import org.quaia.core.tools.AbstractTools;

public class UiAbstractTools extends AbstractTools {
    public static final String AGENT_PATH = "common/ui_state_checker";
    public static final String UI_STATE_CHECKER_PROMPT_FILE = "ui_state_checker_prompt.md";
    protected final UiStateCheckAgent uiStateCheckAgent;

    protected UiAbstractTools(UiStateCheckAgent uiStateCheckAgent) {
        this.uiStateCheckAgent = uiStateCheckAgent;
    }
}