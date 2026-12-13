// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.guard;

import ai.djl.huggingface.tokenizers.Encoding;
import org.quaia.guard.InjectionClassifier.ChunkScore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Classifiers on a character-level fixture tokenizer with a scripted scorer, for the tests that run without the model. */
public final class TestInjectionClassifiers {
    /** A model directory whose tokenizer gives one token per character between {@code [CLS]} and {@code [SEP]}, with spaces cleaned up. */
    public static final Path MODEL_FILES = Path.of("src/test/resources/org/quaia/guard/fixture_model");
    private static final List<String> TOKENIZER_FILES = List.of("tokenizer.json", "tokenizer_config.json");

    private TestInjectionClassifiers() {
    }

    /** A classifier whose scorer finds an injection in every chunk that holds the marker text. */
    public static InjectionClassifier flaggingChunksWith(String marker) {
        return flaggingChunksWith(MODEL_FILES, marker);
    }

    /** A classifier that loads the tokenizer from the directory and whose scorer finds an injection in every chunk with the marker. */
    public static InjectionClassifier flaggingChunksWith(Path modelDirectory, String marker) {
        return new InjectionClassifier(modelDirectory, _ -> chunk -> textOf(chunk).contains(marker)
                ? new ChunkScore("INJECTION", 0.99)
                : new ChunkScore("SAFE", 0.99));
    }

    /** Copies the tokenizer files of the fixture model into a directory, so that a classifier on it loads from then on. */
    public static void copyTokenizerFiles(Path directory) throws IOException {
        for (var file : TOKENIZER_FILES) {
            Files.copy(MODEL_FILES.resolve(file), directory.resolve(file));
        }
    }

    private static String textOf(Encoding chunk) {
        return String.join("", chunk.getTokens());
    }
}
