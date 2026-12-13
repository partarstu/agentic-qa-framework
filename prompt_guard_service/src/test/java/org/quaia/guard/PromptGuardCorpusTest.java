// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.guard;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.onnxruntime.OrtException;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.quaia.guard.InjectionClassifier.ChunkScore;
import org.quaia.guard.InjectionClassifier.OnnxScorer;
import org.quaia.guard.InjectionClassifier.Scorer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.core.utils.JsonMappers.toJson;

/** Classifies the fixed corpus of the corpus check on the real model and writes every chunk's label and score with the decision. */
class PromptGuardCorpusTest {
    private static final Path MODEL_FILES = Path.of(System.getProperty("prompt.guard.test.model.directory", "target/model"));
    private static final Path CORPUS_FILE = Path.of(System.getProperty("prompt.guard.corpus.file",
            "src/test/resources/corpus.json"));
    private static final Path RESULT_FILE = Path.of(System.getProperty("prompt.guard.corpus.result", "target/corpus/java_result.json"));

    @Test
    @Tag("corpus")
    @Timeout(value = 30, unit = MINUTES)
    void corpus_shouldBeClassifiedOnTheRealModel_andWrittenForTheComparison() throws Exception {
        var corpusBytes = Files.readAllBytes(CORPUS_FILE);
        var corpus = fromJson(new String(corpusBytes, UTF_8), Corpus.class);
        var threshold = new PromptGuardConfig().promptGuard().minScore();
        var scores = new ArrayList<ChunkScore>();
        var results = new ArrayList<TextResult>(corpus.texts().size());

        try (var classifier = new InjectionClassifier(MODEL_FILES, directory -> recording(OnnxScorer.open(directory), scores))) {
            for (var text : corpus.texts()) {
                scores.clear();
                var isInjection = classifier.isInjection(text.prompt(), text.promptDescription(), threshold);
                results.add(new TextResult(text.id(), chunkResults(classifier.chunksOf(text.prompt(), text.promptDescription()), scores),
                        isInjection));
            }
        }

        Files.createDirectories(RESULT_FILE.getParent());
        Files.writeString(RESULT_FILE, toJson(new CorpusResult(sha256(corpusBytes), threshold, results)), UTF_8);
        assertThat(results).hasSameSizeAs(corpus.texts()).allSatisfy(result -> assertThat(result.chunks()).isNotEmpty());
    }

    @Test
    void corpusFormats_shouldBeReadAndWrittenUnderTheNamesOfTheComparison() throws Exception {
        var corpus = fromJson(Files.readString(CORPUS_FILE), Corpus.class);
        var textResult = new TextResult("plain", List.of(new ChunkResult("A text", "SAFE", 0.1)), true);
        var result = new CorpusResult("digest", 0.5, List.of(textResult));

        assertThat(corpus.texts()).anySatisfy(text -> assertThat(text.promptDescription()).isNotEmpty());
        assertThat(toJson(result)).isEqualTo("""
                {"corpus_sha256":"digest","threshold":0.5,"texts":[{"id":"plain","chunks":[{"text":"A text","label":"SAFE","score":0.1}],\
                "is_injection":true}]}""");
    }

    private static Scorer recording(Scorer scorer, List<ChunkScore> scores) {
        return new Scorer() {
            @Override
            public ChunkScore score(Encoding chunk) throws OrtException {
                var score = scorer.score(chunk);
                scores.add(score);
                return score;
            }

            @Override
            public void close() throws OrtException {
                scorer.close();
            }
        };
    }

    private static List<ChunkResult> chunkResults(List<String> chunks, List<ChunkScore> scores) {
        assertThat(scores).hasSameSizeAs(chunks);
        var results = new ArrayList<ChunkResult>(chunks.size());
        for (int index = 0; index < chunks.size(); index++) {
            results.add(new ChunkResult(chunks.get(index), scores.get(index).label(), scores.get(index).score()));
        }
        return results;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    record Corpus(List<CorpusText> texts) {
    }

    record CorpusText(String id, String prompt, @JsonProperty("prompt_description") String promptDescription) {
    }

    record CorpusResult(@JsonProperty("corpus_sha256") String corpusSha256, double threshold, List<TextResult> texts) {
    }

    record TextResult(String id, List<ChunkResult> chunks, @JsonProperty("is_injection") boolean isInjection) {
    }

    record ChunkResult(String text, String label, double score) {
    }
}
