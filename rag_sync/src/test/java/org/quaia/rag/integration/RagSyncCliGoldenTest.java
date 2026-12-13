// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static org.quaia.rag.integration.RagSyncStack.JSON;
import static org.quaia.rag.integration.RagSyncStack.METADATA_COLLECTION;
import static org.quaia.rag.integration.RagSyncStack.fieldNamesOf;

/** The golden cases of the job's command line, recorded from the reference runner against the e2e stack's stand-ins, replayed in order. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagSyncCliGoldenTest {
    private static final String GOLDEN_CASES = "/integration/cli_golden.json";
    private static final String HOLD_THE_LOCK = "hold the scope's lock";

    private final RagSyncStack stack = new RagSyncStack();

    @AfterAll
    void stopTheStack() {
        stack.close();
    }

    @TestFactory
    Stream<DynamicTest> runCli_shouldEndEachGoldenCaseWithItsRecordedExitCodeAndOutcome() throws IOException {
        JsonNode goldenCases;
        try (var input = RagSyncCliGoldenTest.class.getResourceAsStream(GOLDEN_CASES)) {
            goldenCases = JSON.readTree(input);
        }
        var cases = new ArrayList<DynamicTest>();
        for (var goldenCase : goldenCases.path("cases")) {
            cases.add(dynamicTest(goldenCase.path("name").asText(), () -> replay(goldenCase)));
        }
        return cases.stream();
    }

    private void replay(JsonNode goldenCase) {
        var expectedOutcome = goldenCase.path("outcome");
        var scope = expectedOutcome.path("scope").asText();
        if (HOLD_THE_LOCK.equals(goldenCase.path("before").asText())) {
            stack.acquireLock("jira", "HARNESS");
        }
        var outcomeBefore = outcomeOf(scope);
        var arguments = JSON.convertValue(goldenCase.path("arguments"), String[].class);

        int exitCode = stack.runCli(arguments);

        assertThat(exitCode).isEqualTo(goldenCase.path("exit_code").asInt());
        if (expectedOutcome.isNull()) {
            assertThat(outcomeOf(scope)).isEqualTo(outcomeBefore);
        } else {
            assertThat(outcomeOf(scope)).contains(expectedOutcome);
        }
    }

    /** The stored outcome of the scope without its timestamps. */
    private Optional<JsonNode> outcomeOf(String scope) {
        List<JsonNode> outcomes = stack.payloads(METADATA_COLLECTION).stream()
                .filter(payload -> payload.path("kind").asText().equals("sync-outcome") && payload.path("scope").asText().equals(scope))
                .toList();
        if (outcomes.isEmpty()) {
            return Optional.empty();
        }
        var outcome = (ObjectNode) outcomes.getLast().deepCopy();
        outcome.remove(fieldNamesOf(outcome).stream().filter(name -> name.endsWith("At")).toList());
        return Optional.of(outcome);
    }
}
