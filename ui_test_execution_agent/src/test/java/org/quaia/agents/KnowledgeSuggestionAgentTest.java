// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.internal.Json;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.agents.KnowledgeSuggestionAgent.KnowledgeSuggestionResult;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeSuggestionAgentTest {
    @Nested
    class KnowledgeSuggestionResultTests {
        @Test
        void jsonDeserialization_shouldAcceptExpectedResultsArray() {
            var json = suggestionJson("[\"First result\", \"Second result\"]");

            var result = Json.fromJson(json, KnowledgeSuggestionResult.class);

            assertThat(result.suggestedExpectedResults()).containsExactly("First result", "Second result");
            assertThat(result.suggestedExpectedResultsText()).isEqualTo("First result%nSecond result".formatted());
        }

        @Test
        void jsonDeserialization_shouldAcceptExpectedResultsString() {
            var json = suggestionJson("\"Single result\"");

            var result = Json.fromJson(json, KnowledgeSuggestionResult.class);

            assertThat(result.suggestedExpectedResults()).containsExactly("Single result");
            assertThat(result.suggestedExpectedResultsText()).isEqualTo("Single result");
        }

        @Test
        void jsonDeserialization_shouldReadTheSuggestedNegatedEffects() {
            var json = """
                    {
                      "suggestedPreconditions": ["the dialog is open"],
                      "suggestedEffects": ["the form is shown"],
                      "suggestedNegatedEffects": ["the dialog is open"],
                      "suggestedExpectedResults": [],
                      "suggestedChildSteps": [],
                      "isAtomicSuggestion": true
                    }
                    """;

            var result = Json.fromJson(json, KnowledgeSuggestionResult.class);

            assertThat(result.suggestedNegatedEffects()).containsExactly("the dialog is open");
        }

        private static String suggestionJson(String expectedResultsJson) {
            return """
                    {
                      "suggestedPreconditions": [],
                      "suggestedEffects": [],
                      "suggestedExpectedResults": %s,
                      "suggestedChildSteps": [],
                      "isAtomicSuggestion": true
                    }
                    """.formatted(expectedResultsJson);
        }
    }
}
