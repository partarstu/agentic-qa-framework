// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.guard;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.nio.file.Path;

/** The settings of the prompt guard service that no other service reads. */
@Singleton
public class PromptGuardConfig extends AgentConfig {
    private final ConfigProperty<Path> modelPath;

    @Inject
    public PromptGuardConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public PromptGuardConfig(@NotNull Function<String, String> environment) {
        super(environment);
        this.modelPath = loadProperty("prompt.guard.model.path", "PROMPT_INJECTION_DETECTION_MODEL_PATH", Path::of, false);
    }

    /** The directory of the classifier's model and tokenizer files, relative to the working directory unless absolute. */
    public @NotNull Path getModelPath() {
        return modelPath.value();
    }
}
