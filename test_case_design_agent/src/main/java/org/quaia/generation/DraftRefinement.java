// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.generation;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.chat.ChatModel;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.FinalResult;
import org.quaia.design.DesignSession;
import org.quaia.design.DesignSession.RefinementNote;
import org.quaia.dto.DesignedTestCase;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** An optional rework of a design's new and changed test cases after their generation or fix, which also adds to their review. */
public interface DraftRefinement {

    /** The refiner of the designs, built once from the agent's models and sub-agents, or none while the rework is switched off. */
    @NotNull Optional<Refiner> refiner(@NotNull SubAgents subAgents);

    /** The text of each named slot of the review prompts; a slot without text stays empty. */
    @NotNull Map<String, String> reviewPromptSlots();

    /** The further categories a review finding may take, which the review prompts describe. */
    @NotNull Set<String> findingCategories();

    /** Reworks the test cases of one generation or fix. */
    interface Refiner {
        /** Reworks the test cases but the kept ones, given by their positions, and returns all of them with a note per reworked one. */
        @NotNull Refined refine(@NotNull DesignSession session, @NotNull List<Content> context, @NotNull List<DesignedTestCase> testCases,
                                @NotNull Set<Integer> kept);

        /** The sentence a step's summary ends with for the test cases whose rework could not run. */
        @NotNull String failureNote(@NotNull List<String> testCaseIds);
    }

    /** The models and sub-agents of the design agent that a refiner may build. */
    interface SubAgents {
        @NotNull ChatModel generationModel(@NotNull String operation);

        <A, S extends FinalResult> @NotNull A subAgent(@NotNull Class<A> agentType, @NotNull String operation, @NotNull Class<S> resultType,
                                                       @NotNull ChatModel chatModel, @NotNull String systemPrompt,
                                                       @NotNull List<?> resultTools);
    }

    /** The test cases after a rework, and the note of each reworked one by its position. */
    record Refined(@NotNull List<DesignedTestCase> testCases, @NotNull Map<Integer, RefinementNote> notes) {
        public Refined {
            testCases = List.copyOf(testCases);
            notes = Map.copyOf(notes);
        }
    }
}
