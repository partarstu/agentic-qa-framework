// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.model.node;

import org.quaia.core.exceptions.ToolExecutionException.ErrorCategory;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;


public record FailureContext(
        UUID id,
        String symptom,
        ErrorCategory category,
        String resolution,
        int occurrences,
        Instant lastOccurred,
        Mode mode
) implements IEntity {

    public static final String LABEL = "FailureContext";
    public static final String PROP_SYMPTOM = "symptom";
    public static final String PROP_SYMPTOM_NORMALIZED = "symptomNormalized";
    public static final String PROP_CATEGORY = "category";
    public static final String PROP_RESOLUTION = "resolution";
    public static final String PROP_OCCURRENCES = "occurrences";
    public static final String PROP_LAST_OCCURRED = "lastOccurred";
    public static final String PROP_MODE = "mode";
    public static final String PROP_EXPIRED_AT = "expiredAt";

    public enum Mode {
        SUPERVISED,
        UNATTENDED
    }

    public FailureContext {
        Objects.requireNonNull(symptom, "symptom cannot be null");
        Objects.requireNonNull(category, "category cannot be null");
        Objects.requireNonNull(resolution, "resolution cannot be null");
        Objects.requireNonNull(mode, "mode cannot be null");
    }
}