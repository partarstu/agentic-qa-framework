// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.model.chat.ChatModel;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

/** Lets an integration test put its scripted model behind the prompt guard of the configuration, as {@link ModelFactory} does for every model. */
public final class ScreenedModels {
    private ScreenedModels() {
    }

    public static @NotNull ChatModel screenedByThePromptGuard(@NotNull ChatModel model, @NotNull AgentConfig config) {
        return new GuardedChatModel(model, PromptGuard.from(config));
    }
}
