// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.util.Optional;

/**
 * @param checkEnabled whether every model request is screened for prompt injection by the prompt-guard service before it is sent
 * @param minScore     the score from which the prompt-guard service flags a text as an injection
 */
public record PromptGuardSettings(boolean checkEnabled, double minScore, @NotNull Optional<String> serviceUrl) {

    public static @NotNull PromptGuardSettings load(@NotNull ConfigSource source) {
        return new PromptGuardSettings(
                source.loadPropertyAsFlag("prompt.injection.check.enabled", "PROMPT_INJECTION_CHECK_ENABLED").value(),
                source.loadPropertyAsDouble("prompt.injection.min.score", "PROMPT_INJECTION_MIN_SCORE", false).value(),
                ConfigSource.nonBlank(source.loadPropertyAsString("prompt.guard.service.url", "PROMPT_GUARD_SERVICE_URL", false)));
    }
}
