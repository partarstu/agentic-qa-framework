// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.jetbrains.annotations.NotNull;

import static java.util.Objects.requireNonNullElse;

/** The prompt guard service's check of a text: the request the agents send and the answer the service gives. */
public final class PromptGuardCheck {
    private PromptGuardCheck() {
    }

    /**
     * Asks whether the text, introduced to the classifier by the description, is a prompt injection at the threshold.
     *
     * @throws IllegalArgumentException when the prompt or the threshold is missing
     */
    public record Request(@NotNull String prompt, @NotNull String promptDescription, @NotNull Double threshold) {
        public Request {
            if (prompt == null) {
                throw new IllegalArgumentException("prompt is required");
            }
            if (threshold == null) {
                throw new IllegalArgumentException("threshold is required");
            }
            promptDescription = requireNonNullElse(promptDescription, "");
        }
    }

    /** Whether the checked text is a prompt injection. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Response(boolean isInjection) {
    }
}
