// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.panel.OperatorPrompts;

import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class SpinnerToolsTest {
    @Mock
    private OperatorPrompts operatorPrompts;

    @Test
    void showSpinner_shouldShowTheMessageAsTheOperatorStatus() {
        new SpinnerTools(operatorPrompts).showSpinner("Locating the Save button...");

        verify(operatorPrompts).showStatus("Locating the Save button...");
    }

    @Test
    void hideSpinner_shouldClearTheOperatorStatus() {
        new SpinnerTools(operatorPrompts).hideSpinner();

        verify(operatorPrompts).clearStatus();
    }
}
