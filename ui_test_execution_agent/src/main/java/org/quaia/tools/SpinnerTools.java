// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.quaia.panel.OperatorPrompts;

import jakarta.inject.Singleton;

@Singleton
public class SpinnerTools {
    private final OperatorPrompts operatorPrompts;

    public SpinnerTools(OperatorPrompts operatorPrompts) {
        this.operatorPrompts = operatorPrompts;
    }

    @Tool("Displays a spinner with the given message.")
    public void showSpinner(@P("The message to display on the spinner") String message) {
        operatorPrompts.showStatus(message);
    }

    @Tool("Hides the currently visible spinner.")
    public void hideSpinner() {
        operatorPrompts.clearStatus();
    }
}
