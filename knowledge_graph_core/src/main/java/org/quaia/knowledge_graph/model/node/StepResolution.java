// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.model.node;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.model.TestExecutionContext.ContextEntry.StepType;

import java.util.List;
import java.util.UUID;

/**
 * How one precondition or test step of a run was resolved to a procedure: by the knowledge graph or by the operator, which
 * candidates the match offered with their scores, and how the item ended.
 */
public record StepResolution(@NotNull UUID id, int sequence, @NotNull StepType itemType, @NotNull String itemDescription,
                             @NotNull Source source, @Nullable MatchConfidence confidence, @NotNull List<Candidate> candidates,
                             boolean wasDemoted, boolean demotedDueToPrerequisites, @Nullable UUID chosenProcedureId,
                             @NotNull Outcome outcome, long durationMs) {
    public static final String LABEL = "StepResolution";
    public static final String PROP_ITEM_TYPE = "itemType";
    public static final String PROP_ITEM_DESCRIPTION = "itemDescription";
    public static final String PROP_SOURCE = "source";
    public static final String PROP_CONFIDENCE = "confidence";
    public static final String PROP_CANDIDATES = "candidates";
    public static final String PROP_WAS_DEMOTED = "wasDemoted";
    public static final String PROP_DEMOTED_DUE_TO_PREREQUISITES = "demotedDueToPrerequisites";
    public static final String PROP_OUTCOME = "outcome";
    public static final String PROP_DURATION_MS = "durationMs";
    public static final int MAX_ITEM_DESCRIPTION_LENGTH = 500;

    public StepResolution {
        candidates = List.copyOf(candidates);
        if (itemDescription.length() > MAX_ITEM_DESCRIPTION_LENGTH) {
            itemDescription = itemDescription.substring(0, MAX_ITEM_DESCRIPTION_LENGTH);
        }
    }

    public enum Source { KNOWLEDGE, OPERATOR_SELECTED, OPERATOR_CREATED, UNRESOLVED }

    public enum Outcome { SUCCEEDED, FAILED, NOT_EXECUTED }

    /** A procedure the match offered, with the values its re-ranking used. */
    public record Candidate(@NotNull UUID procedureId, @NotNull String description, double semanticScore, int satisfiedPrerequisites,
                            int totalPrerequisites, int sharedParentCount, boolean lowStability,
                            @NotNull List<String> unmetPrerequisites) {
        public Candidate {
            unmetPrerequisites = List.copyOf(unmetPrerequisites);
        }
    }

    /**
     * Confidence level of a semantic match.
     */
    public enum MatchConfidence {
        /** Score at or above the high confidence threshold: the match can be auto-executed. */
        HIGH,
        /** Score at or above the low but below the high threshold: the caller decides, e.g. asks the user to confirm. */
        LOW
    }
}
