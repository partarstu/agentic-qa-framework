// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

/** Thrown when the run is interrupted, e.g. cancelled, while it waits for the operator; the interrupt flag stays set. */
public final class OperatorPromptInterruptedException extends RuntimeException {
    public OperatorPromptInterruptedException(String message) {
        super(message);
    }
}
