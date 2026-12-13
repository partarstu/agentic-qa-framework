// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.quaia.UiTestAgentConfig;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.environment;

/**
 * Scores labelled phrase pairs of real procedure wording, English and German, with the embedding model and checks that the configured
 * thresholds separate them; it needs the model files at {@code knowledge.embedding.model.path} and downloads them there when missing.
 */
class EmbeddingThresholdCalibrationTest {
    private static final String FIXTURE = "/embedding_calibration/phrase_pairs.tsv";

    @Test
    @Tag("retrieval")
    @Timeout(value = 30, unit = MINUTES)
    void thresholds_shouldSeparateTheLabelledPairs() throws Exception {
        var config = new UiTestAgentConfig(environment(Map.of()));
        var violations = new ArrayList<String>();
        try (var embeddingService = new EmbeddingService(config)) {
            for (var pair : readPairs()) {
                var score = normalizedScore(embeddingService, pair);
                if (!isWithinThresholds(pair, score, config)) {
                    violations.add("%s %s %.4f: '%s' | '%s'".formatted(pair.kind(), pair.label(), score, pair.first(), pair.second()));
                }
            }
        }

        assertThat(violations).isEmpty();
    }

    private static boolean isWithinThresholds(PhrasePair pair, double score, UiTestAgentConfig config) {
        var low = config.getKnowledgeMatchConfidenceLow();
        var high = config.getKnowledgeMatchConfidenceHigh();
        var satisfies = config.getSatisfiesSimilarityThreshold();
        return switch ("%s/%s".formatted(pair.kind(), pair.label())) {
            case "STEP/auto" -> score >= high;
            case "STEP/candidate" -> score >= low;
            case "STEP/distinct" -> score < high;
            case "STEP/unrelated" -> score < low;
            case "SATISFIES/satisfied" -> score >= satisfies;
            case "SATISFIES/unsatisfied" -> score < satisfies;
            case "ELEMENT/target" -> score >= config.getElementRetrievalMinTargetScore();
            case "ELEMENT/general" -> score >= config.getElementRetrievalMinGeneralScore();
            case "ELEMENT/unrelated" -> score < config.getElementRetrievalMinGeneralScore();
            default -> throw new IllegalArgumentException("Unknown label %s/%s".formatted(pair.kind(), pair.label()));
        };
    }

    // Neo4j's vector indexes score (1 + cosine) / 2, the scale of every threshold.
    private static double normalizedScore(EmbeddingService embeddingService, PhrasePair pair) {
        var first = embeddingService.embed(pair.first()).vector();
        var second = embeddingService.embed(pair.second()).vector();
        double cosine = 0;
        for (int index = 0; index < first.length; index++) {
            cosine += first[index] * second[index];
        }
        return (1 + cosine) / 2;
    }

    private static List<PhrasePair> readPairs() throws IOException, URISyntaxException {
        var fixture = Path.of(Objects.requireNonNull(EmbeddingThresholdCalibrationTest.class.getResource(FIXTURE)).toURI());
        return Files.readAllLines(fixture, UTF_8).stream()
                .filter(line -> !line.isBlank())
                .map(line -> line.split("\t"))
                .map(columns -> new PhrasePair(columns[0], columns[1], columns[2], columns[3]))
                .toList();
    }

    private record PhrasePair(String kind, String label, String first, String second) {
    }
}
