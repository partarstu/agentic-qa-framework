// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.embedding;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.nio.file.Path;

/** The settings of the embedding service that no other service reads; the batch limit is the one its clients share. */
@Singleton
public class EmbeddingConfig extends AgentConfig {
    private final ConfigProperty<String> textModelName;
    private final ConfigProperty<Path> textModelPath;
    private final ConfigProperty<Integer> maxTextLength;
    private final ConfigProperty<Integer> tokenBudget;

    /**
     * Loads the settings.
     *
     * @throws IllegalArgumentException when the text length limit is no integer or the token budget is no positive integer
     */
    @Inject
    public EmbeddingConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public EmbeddingConfig(@NotNull Function<String, String> environment) {
        super(environment);
        this.textModelName = loadPropertyAsString("embedding.text.model", "EMBEDDING_TEXT_MODEL", false);
        this.textModelPath = loadProperty("embedding.text.model.path", "EMBEDDING_TEXT_MODEL_PATH",
                Path::of, false);
        this.maxTextLength = loadPropertyAsInteger("embedding.max.text.length", "EMBEDDING_MAX_TEXT_LENGTH", false);
        this.tokenBudget = loadPropertyAsInteger("embedding.token.budget", "EMBEDDING_TOKEN_BUDGET", false);
        if (tokenBudget.value() < 1) {
            throw new IllegalArgumentException("The embedding token budget must be positive, but is %d.".formatted(tokenBudget.value()));
        }
    }

    /** The model identity the service reports with every embedding, which the vector store's metadata collection checks. */
    public @NotNull String getTextModelName() {
        return textModelName.value();
    }

    /** The directory of the text model's files, relative to the working directory unless absolute. */
    public @NotNull Path getTextModelPath() {
        return textModelPath.value();
    }

    /** The most characters (Unicode code points) one text may have. */
    public int getMaxTextLength() {
        return maxTextLength.value();
    }

    /** The most tokens the model encodes at once over all requests, which bounds its memory; a longer text is refused. */
    public int getTokenBudget() {
        return tokenBudget.value();
    }
}
