// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.exceptions;

import org.jetbrains.annotations.NotNull;

/**
 * Thrown when a model request is stopped before it is sent, because the prompt guard flagged its input or could not check it.
 */
public sealed class PromptGuardException extends RuntimeException {
    public PromptGuardException(@NotNull String message) {
        super(message);
    }

    public PromptGuardException(@NotNull String message, @NotNull Throwable cause) {
        super(message, cause);
    }

    /** The prompt guard flagged the input as a prompt injection, unlike a check that could not be made. */
    public static final class InjectionDetected extends PromptGuardException {
        public InjectionDetected(@NotNull String message) {
            super(message);
        }
    }
}
